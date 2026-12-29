package com.fitcore.api.domain.trainer.paid;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;

/**
 * AI 서버로 나가는 모든 요청에 걸린다. 어느 컨트롤러나 서비스에서 부르든 계정 확인과 횟수(V21), 금액 예약(V22)을
 * 모두 통과해야 전송된다. 상태 확인(GET /api/ai/health)만 예외이며, PaidAiRoute 에 없는 경로는 보내지 않는다.
 *
 * <p>다시 보내지 않는다. 결과가 확실하지 않으면 예약을 풀지 않으므로 실제보다 많이 차감될 수는 있어도 적게
 * 차감되지는 않는다.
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

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
        throws IOException {
        if (isHealthCheck(request)) {
            return execution.execute(request, body);
        }
        PaidAiRoute route = PaidAiRoute.of(request);
        requireFirstAttemptOutsideTransaction();
        String token = gate.reserveCall(route);
        markAttempted();
        BudgetHold hold = route.external() ? reserveCost(route) : null;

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
        try {
            ClientHttpResponse response = execution.execute(request, body);
            receipt = PaidAiReceipt.read(response, hold);
            return response;
        } finally {
            settle(route, hold, receipt);
        }
    }

    private BudgetHold reserveCost(PaidAiRoute route) {
        try {
            BudgetHold hold = budgets.getObject()
                .reserve(UUID.randomUUID().toString(), POOL, route.costFeature().name());
            if (usable(hold)) {
                return hold;
            }
            log.warn("event=ai_budget_hold_invalid route={}", route);
        } catch (RuntimeException e) {
            log.warn("event=ai_budget_reserve_refused route={} type={}", route, e.getClass().getSimpleName());
        }
        throw PaidAiException.unavailable();
    }

    /** 실패해도 응답은 그대로 전달한다. 정산하지 못한 예약은 HELD 로 남아 계속 차감된다. */
    private void settle(PaidAiRoute route, BudgetHold hold, PaidAiReceipt receipt) {
        if (receipt == PaidAiReceipt.UNKNOWN) {
            log.warn("event=ai_budget_usage_unknown route={}", route);
        }
        try {
            budgets.getObject().settle(hold.reservationId(), receipt.usage(), receipt.inputTokens(),
                receipt.outputTokens());
        } catch (RuntimeException e) {
            log.warn("event=ai_budget_settle_failed route={} type={}", route, e.getClass().getSimpleName());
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
     * 회원 요청 하나에 AI 요청은 한 번뿐이다. 코드가 다시 보내려 하면 횟수와 금액을 더 쓰기 전에 막는다.
     * 트랜잭션 안에서도 막는다. 호출한 쪽이 취소하면 이미 보낸 요청의 금액 예약까지 사라질 수 있다.
     */
    private static void requireFirstAttemptOutsideTransaction() {
        RequestAttributes incoming = RequestContextHolder.getRequestAttributes();
        boolean attempted = incoming != null
            && incoming.getAttribute(ATTEMPTED, RequestAttributes.SCOPE_REQUEST) != null;
        if (attempted || TransactionSynchronizationManager.isActualTransactionActive()) {
            log.warn("event=paid_ai_call_blocked repeated={}", attempted);
            throw PaidAiException.unavailable();
        }
    }

    private static void markAttempted() {
        RequestAttributes incoming = RequestContextHolder.getRequestAttributes();
        if (incoming != null) {
            incoming.setAttribute(ATTEMPTED, Boolean.TRUE, RequestAttributes.SCOPE_REQUEST);
        }
    }

    private static boolean isHealthCheck(HttpRequest request) {
        return HttpMethod.GET.equals(request.getMethod()) && request.getURI().getPath().endsWith("/api/ai/health");
    }
}
