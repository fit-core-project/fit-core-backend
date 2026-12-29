package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fitcore.api.domain.trainer.cost.AiBudgetException;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetBlock;
import com.fitcore.api.domain.trainer.cost.BudgetHold;

/** 전송 직전의 예약, 헤더, 정산만 본다. 네트워크와 DB 는 쓰지 않는다. */
class PaidAiInterceptorTest {
    private static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final String RESERVATION = "11111111-2222-4333-8444-555555555555";
    private static final String OTHER_RESERVATION = "99999999-2222-4333-8444-555555555555";
    private static final String REQUEST = "77777777-2222-4333-8444-555555555555";
    private static final BudgetHold HOLD =new BudgetHold(RESERVATION, "synthetic-model", 1000, 200);
    private static final byte[] BODY = {1};

    private final PaidAiGate gate = mock(PaidAiGate.class);
    private final AiBudgetService budget = mock(AiBudgetService.class);
    private final ClientHttpRequestExecution execution = mock(ClientHttpRequestExecution.class);
    private final PaidAiInterceptor interceptor = new PaidAiInterceptor(gate,
        new StaticListableBeanFactory(Map.of("budget", budget)).getBeanProvider(AiBudgetService.class));

    @BeforeEach
    void setUp() {
        when(gate.reserveCall(any())).thenReturn(TOKEN);
        AdmissionFixture.admitWithoutCredits(gate);
        when(budget.reserve(anyString(), anyString(), anyString())).thenReturn(HOLD);
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @ParameterizedTest
    @CsvSource({
        "POST, /api/ai/embeddings", "POST, /api/ai/generate-routine/", "POST, /api/ai/generate-routine%2F..",
        "POST, /api/ai/parse-log?debug=1", "POST, /api/ai/health", "POST, /generate-routine",
        "GET, /api/ai/parse-diet", "PUT, /api/ai/stt"
    })
    void anythingOutsideTheApprovedRoutesIsNeverSentOrCounted(String method, String path) {
        var request = new MockClientHttpRequest(HttpMethod.valueOf(method), URI.create("http://ai.test" + path));

        assertUnavailable(request);

        verifyNoInteractions(gate, budget, execution);
    }

    @Test
    void ownHeadersReplaceWhateverTheRequestAlreadyCarried() throws Exception {
        MockClientHttpRequest request = post("/parse-diet");
        for (String name : new String[]{"X-Fitcore-Internal-Token", "X-Fitcore-Reservation-Id", "X-Fitcore-Model",
            "X-Fitcore-Max-Input", "X-Fitcore-Max-Output"}) {
            request.getHeaders().add(name, "forged");
        }
        respond(HttpStatus.OK, new HttpHeaders());

        interceptor.intercept(request, BODY, execution);

        HttpHeaders sent = request.getHeaders();
        assertThat(sent.get("X-Fitcore-Internal-Token")).containsExactly(TOKEN);
        assertThat(sent.get("X-Fitcore-Reservation-Id")).containsExactly(RESERVATION);
        assertThat(sent.get("X-Fitcore-Model")).containsExactly("synthetic-model");
        assertThat(sent.get("X-Fitcore-Max-Input")).containsExactly("1000");
        assertThat(sent.get("X-Fitcore-Max-Output")).containsExactly("200");
    }

    @Test
    void localSpeechCarriesOnlyTheTokenAndNeverTouchesTheBudget() throws Exception {
        MockClientHttpRequest request = post("/stt");
        request.getHeaders().add("X-Fitcore-Reservation-Id", "forged");
        request.getHeaders().add("X-Fitcore-Model", "forged");
        respond(HttpStatus.OK, receipt(RESERVATION, "SETTLED", "10", "20"));

        interceptor.intercept(request, BODY, execution);

        assertThat(request.getHeaders().get("X-Fitcore-Internal-Token")).containsExactly(TOKEN);
        assertThat(request.getHeaders().get("X-Fitcore-Reservation-Id")).isNull();
        assertThat(request.getHeaders().get("X-Fitcore-Model")).isNull();
        verify(gate).reserveCall(PaidAiRoute.STT);
        verify(gate, never()).admit(any(), anyBoolean());
        verifyNoInteractions(budget);
    }

    @Test
    void theTrainerWhoPaysAndTheRequestIdComeFromTheAdmission() throws Exception {
        when(gate.admit(PaidAiRoute.PARSE_DIET, false)).thenReturn(new PaidAiAdmission(REQUEST, false, "trainer"));
        when(budget.reserve(REQUEST, "MEMBER", "DIET", "trainer")).thenReturn(HOLD);
        MockClientHttpRequest request = post("/parse-diet");
        respond(HttpStatus.OK, receipt(RESERVATION, "SETTLED", "10", "20"));

        interceptor.intercept(request, BODY, execution);

        InOrder order = inOrder(gate, budget, execution);
        order.verify(gate).admit(PaidAiRoute.PARSE_DIET, false);
        order.verify(gate).reserveCall(PaidAiRoute.PARSE_DIET);
        order.verify(budget).reserve(REQUEST, "MEMBER", "DIET", "trainer");
        order.verify(execution).execute(any(), any());
        order.verify(budget).settle(RESERVATION, "SETTLED", 10, 20);
        verifyNoMoreInteractions(budget);
        // AI 서버에는 누가 내는지 알리지 않는다.
        assertThat(request.getHeaders().toString()).doesNotContain("trainer", REQUEST);
    }

    @Test
    void aCallNobodyPaysForUsesNoCountAndNoMoney() {
        when(gate.admit(any(), anyBoolean())).thenThrow(PaidAiException.trainerRequired());

        assertThatThrownBy(() -> interceptor.intercept(post("/parse-diet"), BODY, execution))
            .isInstanceOfSatisfying(PaidAiException.class, e -> {
                assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(e.getCode()).isEqualTo("AI_TRAINER_REQUIRED");
            });

        verify(gate, never()).reserveCall(any());
        verifyNoInteractions(budget, execution);
    }

    @ParameterizedTest
    @CsvSource({
        "CREDIT_LIMIT, 429, AI_CREDIT_EXHAUSTED", "DUPLICATE_REQUEST, 409, AI_DUPLICATE_REQUEST",
        "CYCLE_STOP, 503, AI_PAID_UNAVAILABLE", "POOL_LIMIT, 503, AI_PAID_UNAVAILABLE",
        "INVALID_REQUEST, 503, AI_PAID_UNAVAILABLE", "LEDGER_UNAVAILABLE, 503, AI_PAID_UNAVAILABLE"
    })
    void onlyCreditAndDuplicateRefusalsAreExplained(BudgetBlock reason, int status, String code) {
        AiBudgetException refused = mock(AiBudgetException.class);
        when(refused.getReason()).thenReturn(reason);
        when(budget.reserve(any(), any(), any())).thenThrow(refused);

        assertThatThrownBy(() -> interceptor.intercept(post("/parse-diet"), BODY, execution))
            .isInstanceOfSatisfying(PaidAiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(status);
                assertThat(e.getCode()).isEqualTo(code);
                assertThat(e.getRetryAfterSeconds()).isZero();
                assertThat(e.getMessage()).doesNotContainPattern("[0-9]");
            });
        verifyNoInteractions(execution);
    }

    @Test
    void aCallIsNeverFreeByAccident() {
        assertThatThrownBy(() -> new PaidAiAdmission(REQUEST, false, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaidAiAdmission(REQUEST, true, "trainer"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    /** 빈 칸은 헤더가 없다는 뜻이다. HOLD 의 상한은 입력 1000, 출력 200 이다. */
    @ParameterizedTest
    @CsvSource({
        RESERVATION + ", SETTLED, 1000, 200, SETTLED",
        RESERVATION + ", SETTLED, 1, 1, SETTLED",
        RESERVATION + ", UNUSED, , , UNUSED",
        RESERVATION + ", UNKNOWN, , , UNKNOWN",
        RESERVATION + ", UNKNOWN, 10, 20, UNKNOWN",
        // 누락
        ", , , , UNKNOWN",
        ", SETTLED, 10, 20, UNKNOWN",
        RESERVATION + ", , 10, 20, UNKNOWN",
        RESERVATION + ", SETTLED, , 20, UNKNOWN",
        RESERVATION + ", SETTLED, 10, , UNKNOWN",
        // 불일치와 충돌
        OTHER_RESERVATION + ", SETTLED, 10, 20, UNKNOWN",
        OTHER_RESERVATION + ", UNUSED, , , UNKNOWN",
        RESERVATION + ", UNUSED, 10, , UNKNOWN",
        RESERVATION + ", UNUSED, , 20, UNKNOWN",
        // 형식 오류
        RESERVATION + ", settled, 10, 20, UNKNOWN",
        RESERVATION + ", FREE, 10, 20, UNKNOWN",
        RESERVATION + ", SETTLED, 0, 20, UNKNOWN",
        RESERVATION + ", SETTLED, 10, 0, UNKNOWN",
        RESERVATION + ", SETTLED, -10, 20, UNKNOWN",
        RESERVATION + ", SETTLED, 10.5, 20, UNKNOWN",
        RESERVATION + ", SETTLED, 0x10, 20, UNKNOWN",
        RESERVATION + ", SETTLED, 99999999999999999999, 20, UNKNOWN",
        // 상한 초과
        RESERVATION + ", SETTLED, 1001, 20, UNKNOWN",
        RESERVATION + ", SETTLED, 10, 201, UNKNOWN"
    })
    void onlyAnExactReceiptReleasesPartOfTheHold(String reservation, String usage, String input, String output,
                                                 String settledAs) throws Exception {
        ClientHttpResponse response = respond(HttpStatus.OK, receipt(reservation, usage, input, output));

        assertThat(interceptor.intercept(post("/parse-diet"), BODY, execution)).isSameAs(response);

        boolean settled = "SETTLED".equals(settledAs);
        verify(budget).settle(RESERVATION, settledAs, settled ? Integer.valueOf(input) : null,
            settled ? Integer.valueOf(output) : null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Fitcore-Reservation-Id", "X-Fitcore-Usage", "X-Fitcore-Input-Tokens",
        "X-Fitcore-Output-Tokens"})
    void repeatedReceiptHeadersKeepTheHold(String repeated) throws Exception {
        HttpHeaders headers = receipt(RESERVATION, "SETTLED", "10", "20");
        headers.add(repeated, headers.getFirst(repeated));
        respond(HttpStatus.OK, headers);

        interceptor.intercept(post("/parse-diet"), BODY, execution);

        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 400, 422, 429, 500, 503, 504})
    void failedStatusKeepsTheHoldEvenWithAPlausibleReceipt(int status) throws Exception {
        respond(HttpStatus.valueOf(status), receipt(RESERVATION, "UNUSED", null, null));

        interceptor.intercept(post("/parse-diet"), BODY, execution);

        verify(execution).execute(any(), any());
        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
    }

    @Test
    void timeoutKeepsTheHoldAndIsNotRetried() throws Exception {
        when(execution.execute(any(), any())).thenThrow(new SocketTimeoutException("read"));

        assertThatThrownBy(() -> interceptor.intercept(post("/parse-diet"), BODY, execution))
            .isInstanceOf(SocketTimeoutException.class);

        verify(execution).execute(any(), any());
        verify(budget).reserve(anyString(), eq("MEMBER"), eq("DIET"));
        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
        verifyNoMoreInteractions(budget);
    }

    @Test
    void settlementFailureNeitherHidesTheAnswerNorRunsTwice() throws Exception {
        ClientHttpResponse response = respond(HttpStatus.OK, receipt(RESERVATION, "SETTLED", "10", "20"));
        doThrow(new IllegalStateException("db")).when(budget).settle(any(), any(), any(), any());

        assertThat(interceptor.intercept(post("/parse-diet"), BODY, execution)).isSameAs(response);

        verify(budget).settle(any(), any(), any(), any());
    }

    @Test
    void refusedBudgetStopsTheCallAfterTheCount() {
        when(budget.reserve(any(), any(), any())).thenThrow(new IllegalStateException("limit"));

        assertUnavailable(post("/generate-routine"));

        verify(gate).reserveCall(PaidAiRoute.GENERATE_ROUTINE);
        verify(budget).reserve(anyString(), eq("MEMBER"), eq("ROUTINE"));
        verifyNoMoreInteractions(budget);
        verifyNoInteractions(execution);
    }

    @Test
    void refusedCountNeverReachesTheBudget() {
        when(gate.reserveCall(any())).thenThrow(PaidAiException.limitReached(60));

        assertThatThrownBy(() -> interceptor.intercept(post("/parse-diet"), BODY, execution))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));

        verifyNoInteractions(budget, execution);
    }

    @Test
    void missingBudgetServiceClosesPaidCalls() {
        var unwired = new PaidAiInterceptor(gate,
            new StaticListableBeanFactory().getBeanProvider(AiBudgetService.class));

        assertThatThrownBy(() -> unwired.intercept(post("/parse-diet"), BODY, execution))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        verifyNoInteractions(execution);
    }

    @Test
    void missingHoldStopsTheCall() {
        when(budget.reserve(any(), any(), any())).thenReturn(null);
        assertUnavailable(post("/parse-diet"));
        verifyNoInteractions(execution);
    }

    /** BudgetHold 생성자가 값을 검사하더라도 돌도록 가짜 객체를 쓴다. */
    @ParameterizedTest
    @CsvSource({
        ", synthetic-model, 1000, 200",
        "not-a-uuid, synthetic-model, 1000, 200",
        RESERVATION + ", , 1000, 200",
        RESERVATION + ", '', 1000, 200",
        RESERVATION + ", two words, 1000, 200",
        RESERVATION + ", synthetic-model, 0, 200",
        RESERVATION + ", synthetic-model, 1000, -1"
    })
    void holdThatCannotBeSentExactlyStopsTheCall(String id, String model, int maxInput, int maxOutput) {
        BudgetHold broken = mock(BudgetHold.class);
        when(broken.reservationId()).thenReturn(id);
        when(broken.model()).thenReturn(model);
        when(broken.maxInput()).thenReturn(maxInput);
        when(broken.maxOutput()).thenReturn(maxOutput);
        when(budget.reserve(any(), any(), any())).thenReturn(broken);

        assertUnavailable(post("/parse-diet"));

        verify(budget).reserve(any(), any(), any());
        verifyNoMoreInteractions(budget); // 예약을 풀지 않는다.
        verifyNoInteractions(execution);
    }

    @Test
    void oneIncomingRequestCanSendOnlyOnce() throws Exception {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        respond(HttpStatus.INTERNAL_SERVER_ERROR, new HttpHeaders());
        interceptor.intercept(post("/parse-diet"), BODY, execution);

        assertUnavailable(post("/parse-diet"));
        verify(gate).reserveCall(any());
        verify(budget).reserve(any(), any(), any());
        verify(execution).execute(any(), any());

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        interceptor.intercept(post("/parse-diet"), BODY, execution);
        verify(execution, times(2)).execute(any(), any());
    }

    @Test
    void callInsideATransactionIsRefusedBecauseARollbackCouldEraseTheHold() {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertUnavailable(post("/parse-diet"));

        verifyNoInteractions(gate, budget, execution);
    }

    private void assertUnavailable(MockClientHttpRequest request) {
        assertThatThrownBy(() -> interceptor.intercept(request, BODY, execution))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    private static MockClientHttpRequest post(String path) {
        return new MockClientHttpRequest(HttpMethod.POST, URI.create("http://ai.test/api/ai" + path));
    }

    private ClientHttpResponse respond(HttpStatus status, HttpHeaders headers) throws IOException {
        var response = new MockClientHttpResponse(BODY, status);
        response.getHeaders().addAll(headers);
        when(execution.execute(any(), any())).thenReturn(response);
        return response;
    }

    private static HttpHeaders receipt(String reservation, String usage, String input, String output) {
        HttpHeaders headers = new HttpHeaders();
        addIfPresent(headers, "X-Fitcore-Reservation-Id", reservation);
        addIfPresent(headers, "X-Fitcore-Usage", usage);
        addIfPresent(headers, "X-Fitcore-Input-Tokens", input);
        addIfPresent(headers, "X-Fitcore-Output-Tokens", output);
        return headers;
    }

    private static void addIfPresent(HttpHeaders headers, String name, String value) {
        if (value != null) {
            headers.add(name, value);
        }
    }
}
