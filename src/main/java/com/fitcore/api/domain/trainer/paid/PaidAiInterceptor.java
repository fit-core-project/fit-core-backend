package com.fitcore.api.domain.trainer.paid;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import com.fitcore.api.domain.trainer.cost.AiBudgetException;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetBlock;
import com.fitcore.api.domain.trainer.cost.BudgetHold;

/**
 * AI 서버로 나가는 모든 요청에 걸린다. 어느 컨트롤러나 서비스에서 부르든 계정 확인과 횟수(V21), 금액과 크레딧 예약(V22,
 * V50)을 모두 통과해야 전송된다. 상태 확인(GET /api/ai/health)만 예외이며, PaidAiRoute 에 없는 경로는 보내지 않는다.
 *
 * <p>다시 보내지 않는다. 결과가 확실하지 않으면 예약을 풀지 않으므로 실제보다 많이 차감될 수는 있어도 적게
 * 차감되지는 않는다.
 *
 * <p>요청 하나에 유료 호출은 한 번이다. 예외는 /coach-plan 의 둘째 단계(v4) 하나뿐이며, 같은 요청에서 같은 로그인으로 보낸 첫
 * 호출이 정산까지 끝난 v3 선택일 때 한 번만 열린다. 둘째도 계정, 횟수, 금액을 처음부터 따로 확인하고 예약한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaidAiInterceptor implements ClientHttpRequestInterceptor {
    public static final String INTERNAL_TOKEN_HEADER = "X-Fitcore-Internal-Token";
    public static final String RESERVATION_ID_HEADER = "X-Fitcore-Reservation-Id";
    public static final String MODEL_HEADER = "X-Fitcore-Model";
    public static final String MAX_INPUT_HEADER = "X-Fitcore-Max-Input";
    public static final String MAX_OUTPUT_HEADER = "X-Fitcore-Max-Output";

    private static final List<String> OWN_HEADERS = List.of(INTERNAL_TOKEN_HEADER, RESERVATION_ID_HEADER,
        MODEL_HEADER, MAX_INPUT_HEADER, MAX_OUTPUT_HEADER);
    /**
     * 개인 AI 는 역할과 상관없이 모두 이 풀 하나를 나눠 쓴다. 트레이너와 관리자를 받아도 쓸 수 있는 총액은 늘지 않고, 역할에
     * 따라 더 여유 있는 예산을 쓰는 사람도 없다. TRAINER 풀을 쓰는 경로는 여전히 없다.
     */
    private static final String POOL = "MEMBER";
    private static final String ATTEMPTED = PaidAiInterceptor.class.getName() + ".ATTEMPTED";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern MODEL_TEXT = Pattern.compile("[\\x21-\\x7E]{1,80}");

    private final PaidAiGate gate;
    /** V22 빈이 없어도 기동은 되고 유료 호출만 닫힌다. */
    private final ObjectProvider<AiBudgetService> budgets;

    /** 요청의 첫 유료 호출. approval 은 그 호출이 정산된 v3 선택일 때만 채워지고, 다음 시도가 무엇이든 꺼내면서 사라진다. */
    private record Attempt(Authentication login, AtomicReference<Approval> approval) {
    }

    /** 둘째 단계 한 번의 허가. 첫 예약과 모델이 고른 주제에 묶인다. */
    private record Approval(String reservationId, List<String> topics) {
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
        throws IOException {
        if (isHealthCheck(request)) {
            return execution.execute(request, body);
        }
        PaidAiRoute route = PaidAiRoute.of(request);
        Approval approval = requireAllowedAttemptOutsideTransaction(route, body);
        // 크레딧을 낼 사람이 없는 요청이 하루 횟수를 쓰지 않도록 횟수보다 먼저 확인한다.
        PaidAiAdmission admission = route.external() ? gate.admit(route, approval != null) : null;
        String token = gate.reserveCall(route);
        Attempt first = approval == null ? markAttempted() : null;
        BudgetHold hold = admission == null ? null : reserveCost(route, admission, approval);

        HttpHeaders headers = request.getHeaders();
        OWN_HEADERS.forEach(headers::remove);
        headers.set(INTERNAL_TOKEN_HEADER, token);
        if (hold == null) {
            return execution.execute(request, body);
        }
        headers.set(RESERVATION_ID_HEADER, hold.reservationId());
        headers.set(MODEL_HEADER, hold.model());
        headers.set(MAX_INPUT_HEADER, Integer.toString(hold.maxInput()));
        headers.set(MAX_OUTPUT_HEADER, Integer.toString(hold.maxOutput()));

        PaidAiReceipt receipt = PaidAiReceipt.UNKNOWN; // 시간 초과나 연결 오류로 빠져나가도 이 값으로 닫는다.
        ClientHttpResponse response;
        boolean settled = false;
        try {
            response = execution.execute(request, body);
            receipt = PaidAiReceipt.read(response, hold);
        } finally {
            settled = settle(route, hold, receipt);
        }
        boolean planned = first != null && settled && route == PaidAiRoute.COACH_PLAN
            && CoachPlanStage.firstVersion(body) == 3;
        return planned ? approveSecondStage(first, hold, response) : response;
    }

    /** 정산이 끝난 v3 응답을 읽어 보고 둘째 단계를 한 번 허가한다. 부른 쪽은 본문을 처음부터 그대로 읽는다. */
    private static ClientHttpResponse approveSecondStage(Attempt first, BudgetHold hold, ClientHttpResponse response)
        throws IOException {
        try {
            InputStream rest = response.getBody();
            byte[] head = rest.readNBytes(CoachPlanStage.MAX_BODY + 1);
            List<String> topics = response.getStatusCode().value() == 200 ? CoachPlanStage.selected(head) : List.of();
            if (!topics.isEmpty()) {
                first.approval().set(new Approval(hold.reservationId(), topics));
            }
            return new ReadAhead(response, new SequenceInputStream(new ByteArrayInputStream(head), rest));
        } catch (IOException | RuntimeException e) {
            response.close();
            throw e;
        }
    }

    /** 앞부분을 미리 읽은 응답. 본문 말고는 받은 응답 그대로다. */
    private record ReadAhead(ClientHttpResponse response, InputStream body) implements ClientHttpResponse {
        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return response.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return response.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return response.getHeaders();
        }

        @Override
        public InputStream getBody() {
            return body;
        }

        @Override
        public void close() {
            response.close();
        }
    }

    /** 둘째 단계의 예약이 첫 예약과 같으면 한 번 낸 돈으로 두 번 부르는 것이라 보내지 않는다. */
    private BudgetHold reserveCost(PaidAiRoute route, PaidAiAdmission admission, Approval approval) {
        BudgetBlock block = null;
        try {
            AiBudgetService budget = budgets.getObject();
            String feature = route.costFeature().name();
            BudgetHold hold = admission.exempt()
                ? budget.reserve(admission.requestId(), POOL, feature)
                : budget.reserve(admission.requestId(), POOL, feature, admission.trainerId());
            if (usable(hold) && (approval == null || !approval.reservationId().equals(hold.reservationId()))) {
                return hold;
            }
            log.warn("event=ai_budget_hold_invalid route={}", route);
        } catch (RuntimeException e) {
            log.warn("event=ai_budget_reserve_refused route={} type={}", route, e.getClass().getSimpleName());
            block = e instanceof AiBudgetException refused ? refused.getReason() : null;
        }
        // 이 둘만 부른 사람이 알아야 한다. 금액이 모자란 것은 알리지 않는다.
        if (block == BudgetBlock.CREDIT_LIMIT) {
            throw PaidAiException.creditExhausted();
        }
        if (block == BudgetBlock.DUPLICATE_REQUEST) {
            throw PaidAiException.duplicateRequest();
        }
        throw PaidAiException.unavailable();
    }

    /**
     * 실패해도 응답은 그대로 전달한다. 정산하지 못한 예약은 HELD 로 남아 계속 차감된다.
     *
     * @return 쓴 만큼 정산을 마쳤는지. 쓰지 않았거나 확실하지 않으면 false
     */
    private boolean settle(PaidAiRoute route, BudgetHold hold, PaidAiReceipt receipt) {
        if (receipt == PaidAiReceipt.UNKNOWN) {
            log.warn("event=ai_budget_usage_unknown route={}", route);
        }
        try {
            budgets.getObject().settle(hold.reservationId(), receipt.usage(), receipt.inputTokens(),
                receipt.outputTokens());
            return "SETTLED".equals(receipt.usage());
        } catch (RuntimeException e) {
            log.warn("event=ai_budget_settle_failed route={} type={}", route, e.getClass().getSimpleName());
            return false;
        }
    }

    /** 값은 V22 가 정한 그대로 보낸다. 고치거나 채우지 않고, 헤더로 보낼 수 없는 값이면 거부한다. */
    private static boolean usable(BudgetHold hold) {
        return hold != null
            && hold.reservationId() != null && UUID_TEXT.matcher(hold.reservationId()).matches()
            && hold.model() != null && MODEL_TEXT.matcher(hold.model()).matches()
            && hold.maxInput() > 0 && hold.maxOutput() > 0;
    }

    /**
     * 회원 요청 하나에 AI 요청은 한 번뿐이다. 코드가 다시 보내려 하면 횟수와 금액을 더 쓰기 전에 막는다. 허가받은 둘째 단계만
     * 지나가며, 허가는 시도하는 순간 없어지므로 거절되거나 실패해도 다시 보낼 수 없다.
     * 트랜잭션 안에서도 막는다. 호출한 쪽이 취소하면 이미 보낸 요청의 금액 예약까지 사라질 수 있다.
     *
     * @return 둘째 단계의 허가. 첫 호출이면 null
     */
    private static Approval requireAllowedAttemptOutsideTransaction(PaidAiRoute route, byte[] body) {
        RequestAttributes incoming = RequestContextHolder.getRequestAttributes();
        Attempt earlier = incoming == null ? null
            : (Attempt) incoming.getAttribute(ATTEMPTED, RequestAttributes.SCOPE_REQUEST);
        boolean coachPlan = route == PaidAiRoute.COACH_PLAN;
        Approval approval = null;
        boolean allowed;
        if (earlier == null) {
            allowed = !coachPlan || CoachPlanStage.firstVersion(body) > 0;
        } else {
            approval = earlier.approval().getAndSet(null);
            allowed = approval != null && coachPlan && sameLogin(earlier.login())
                && CoachPlanStage.follows(body, approval.topics());
        }
        if (!allowed || TransactionSynchronizationManager.isActualTransactionActive()) {
            log.warn("event=paid_ai_call_blocked repeated={}", earlier != null);
            throw PaidAiException.unavailable();
        }
        return approval;
    }

    /** 첫 호출의 로그인이 그대로 남아 있는지. 계정이 지금도 유효한지는 PaidAiGate 가 DB 로 다시 본다. */
    private static boolean sameLogin(Authentication login) {
        return login != null && login.isAuthenticated()
            && login == SecurityContextHolder.getContext().getAuthentication();
    }

    private static Attempt markAttempted() {
        Attempt attempt = new Attempt(SecurityContextHolder.getContext().getAuthentication(), new AtomicReference<>());
        RequestAttributes incoming = RequestContextHolder.getRequestAttributes();
        if (incoming != null) {
            incoming.setAttribute(ATTEMPTED, attempt, RequestAttributes.SCOPE_REQUEST);
        }
        return attempt;
    }

    private static boolean isHealthCheck(HttpRequest request) {
        return HttpMethod.GET.equals(request.getMethod()) && request.getURI().getPath().endsWith("/api/ai/health");
    }
}
