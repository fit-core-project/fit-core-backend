package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;

/** 한 요청에서 정산된 v3 선택 뒤의 v4 한 번만 더 보내는지 본다. 네트워크와 DB 는 쓰지 않는다. */
class PaidAiSecondStageTest {
    private static final String V1 = "{\"version\":1,\"concepts\":[\"PT\"],\"candidates\":[\"AGENDA\"]}";
    private static final String V2 =
        "{\"version\":2,\"terms\":[\"일정\"],\"selected\":true,\"topic\":\"UNKNOWN\",\"period\":\"TODAY\"}";
    private static final String V3 = "{\"version\":3,\"terms\":[\"일정\",\"출석\"],\"selected\":true,\"topic\":\"UNKNOWN\","
        + "\"period\":\"TODAY\",\"history\":[]}";
    private static final String V4 = "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":["
        + "{\"topic\":\"AGENDA\",\"period\":\"THIS_WEEK_MON\"},{\"topic\":\"ATTENDANCE\",\"period\":\"THIS_MONTH\"}],"
        + "\"guides\":[]}";
    private static final String V4_GUIDE = "{\"version\":4,\"style\":\"STEPS\",\"slots\":["
        + "{\"topic\":\"GUIDE\",\"period\":\"TODAY\"}],\"guides\":[\"pt-propose\"]}";
    private static final String AGENDA = "{\"name\":\"AGENDA\",\"arguments\":{\"period\":\"THIS_WEEK_MON\"}}";
    private static final String ATTENDANCE = "{\"name\":\"ATTENDANCE\",\"arguments\":{\"period\":\"DEFAULT\"}}";
    private static final String GUIDE = "{\"name\":\"GUIDE\",\"arguments\":{\"period\":\"DEFAULT\"}}";
    private static final String CHOSEN = plan("SUMMARY", AGENDA, ATTENDANCE);

    private final PaidAiGate gate = mock(PaidAiGate.class);
    private final AiBudgetService budget = mock(AiBudgetService.class);
    private final PaidAiInterceptor interceptor = new PaidAiInterceptor(gate,
        new StaticListableBeanFactory(Map.of("budget", budget)).getBeanProvider(AiBudgetService.class));
    private final List<String> bodies = new ArrayList<>();
    private final List<String> reservations = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(gate.reserveCall(any())).thenReturn("synthetic-internal-token-0123456789");
        AdmissionFixture.admitWithoutCredits(gate);
        when(budget.reserve(anyString(), anyString(), anyString())).thenAnswer(call -> hold(UUID.randomUUID().toString()));
        incoming();
        login();
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    // ---------------------------------------------------------------- 열리는 경우

    @Test
    void aSettledV3SelectionOpensExactlyOneSeparatelyReservedV4() throws Exception {
        ClientHttpResponse planned = send(V3, CHOSEN);
        assertThat(planned.getBody().readAllBytes()).isEqualTo(CHOSEN.getBytes(StandardCharsets.UTF_8));
        assertThat(planned.getHeaders().get("X-Fitcore-Usage")).containsExactly("SETTLED");

        send(V4, "{}");

        assertThat(bodies).containsExactly(V3, V4);
        assertThat(reservations).hasSize(2).doesNotHaveDuplicates();
        verify(gate, times(2)).reserveCall(PaidAiRoute.COACH_PLAN);
        verify(budget, times(2)).reserve(anyString(), eq("MEMBER"), eq("WORKOUT"));
        for (String reservation : reservations) verify(budget).settle(reservation, "SETTLED", 10, 20);

        for (String third : List.of(V4, V3, V2, V1)) assertBlocked(third);
        assertCalls(2);
    }

    @Test
    void aSingleGuideOpensTheStageToo() throws Exception {
        send(V3, plan("DIRECT", GUIDE));
        send(V4_GUIDE, "{}");
        assertCalls(2);
    }

    // ---------------------------------------------------------------- 첫 단계가 열지 못하는 경우

    @Test
    void v4IsNeverTheFirstCallAndUnknownVersionsAreNotSent() {
        for (String body : List.of(V4, V4_GUIDE, V3.replace(":3,", ":5,"), V3.replace(":3,", ":3.0,"),
            V3.replace(":3,", ":\"3\","), "{\"version\":3,\"version\":4}", V3 + V4, "[]", "null", "", "x")) {
            assertBlocked(body);
        }
        assertCalls(0);
    }

    @Test
    void earlierVersionsKeepTheirSingleCall() throws Exception {
        for (String body : List.of(V1, V2)) {
            incoming();
            send(body, CHOSEN);
            assertBlocked(V4);
        }
        assertCalls(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "not json",
        "{\"version\":2,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "]}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "]}",
        "{\"version\":4,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "],\"template\":\"SUMMARY\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "],\"template\":\"CLARIFY\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "],\"template\":\"FREE\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "],\"template\":\"SUMMARY\",\"note\":\"x\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + ATTENDANCE + "],\"template\":\"SUMMARY\"} {}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "],\"template\":\"SUMMARY\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + AGENDA + "],\"template\":\"SUMMARY\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + "," + GUIDE + "],\"template\":\"SUMMARY\"}",
        "{\"version\":3,\"toolCalls\":[],\"template\":\"SUMMARY\"}",
        "{\"version\":3,\"toolCalls\":[{\"name\":\"UNKNOWN\",\"arguments\":{\"period\":\"DEFAULT\"}}],\"template\":\"CLARIFY\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA + ",{\"name\":\"ATTENDANCE\",\"arguments\":{}}],\"template\":\"SUMMARY\"}",
        "{\"version\":3,\"toolCalls\":[" + AGENDA
            + ",{\"name\":\"ATTENDANCE\",\"arguments\":{\"period\":\"THIS_WEEK_MON\"}}],\"template\":\"SUMMARY\"}"
    })
    void aFirstAnswerThatIsNotAComposableV3SelectionOpensNothing(String answer) throws Exception {
        assertThat(send(V3, answer).getBody().readAllBytes()).isEqualTo(answer.getBytes(StandardCharsets.UTF_8));
        assertBlocked(V4);
        assertCalls(1);
    }

    @Test
    void anOversizedFirstAnswerReachesTheCallerWholeButOpensNothing() throws Exception {
        String large = CHOSEN + " ".repeat(5000);
        assertThat(send(V3, large).getBody().readAllBytes()).hasSize(large.length());
        assertBlocked(V4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNUSED", "UNKNOWN", "settled", ""})
    void withoutASettledReceiptNothingOpens(String usage) throws Exception {
        interceptor.intercept(post("/coach-plan"), bytes(V3), answering(200, usage, CHOSEN));
        assertBlocked(V4);
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 206, 302, 429, 500})
    void onlyAPlain200Opens(int status) throws Exception {
        interceptor.intercept(post("/coach-plan"), bytes(V3), answering(status, "SETTLED", CHOSEN));
        assertBlocked(V4);
    }

    @Test
    void aSettlementThatFailedOrATimeoutOpensNothing() throws Exception {
        doThrow(new IllegalStateException("db")).when(budget).settle(any(), any(), any(), any());
        assertThat(send(V3, CHOSEN).getStatusCode().value()).isEqualTo(200);
        assertBlocked(V4);

        incoming();
        assertThatThrownBy(() -> interceptor.intercept(post("/coach-plan"), bytes(V3), timeout()))
            .isInstanceOf(SocketTimeoutException.class);
        assertBlocked(V4);
    }

    @Test
    void anUnreadableFirstAnswerIsClosedAndOpensNothing() {
        ClientHttpResponse broken = mock(ClientHttpResponse.class);
        assertThatThrownBy(() -> interceptor.intercept(post("/coach-plan"), bytes(V3), (request, body) -> {
            var ready = answering(200, "SETTLED", CHOSEN).execute(request, body);
            when(broken.getStatusCode()).thenReturn(ready.getStatusCode());
            when(broken.getHeaders()).thenReturn(ready.getHeaders());
            when(broken.getBody()).thenThrow(new IOException("reset"));
            return broken;
        })).isInstanceOf(IOException.class);
        verify(broken).close();
        assertBlocked(V4);
    }

    // ---------------------------------------------------------------- 둘째 본문

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"version\":4,\"style\":\"DIRECT\",\"slots\":[#1,#2],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#2,#1],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,#2,#2],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,{\"topic\":\"BODY_TREND\",\"period\":\"TODAY\"}],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,{\"topic\":\"ATTENDANCE\",\"period\":\"DEFAULT\"}],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,{\"topic\":\"ATTENDANCE\",\"period\":\"THIS_WEEK_MON\"}],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,{\"topic\":\"ATTENDANCE\",\"period\":\"TODAY\",\"id\":\"x\"}],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,#2],\"guides\":[\"pt-propose\"]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,#2],\"guides\":[],\"question\":\"x\"}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,#2]}",
        "{\"version\":4,\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,#2],\"guides\":[]}",
        "{\"version\":4.0,\"style\":\"SUMMARY\",\"slots\":[#1,#2],\"guides\":[]}",
        "{\"version\":4,\"style\":\"SUMMARY\",\"slots\":[#1,#2],\"guides\":[]}{}"
    })
    void anyOtherSecondBodyIsRefusedBeforeCountingAndSpendsThePermit(String shape) throws Exception {
        send(V3, CHOSEN);
        assertBlocked(shape.replace("#1", "{\"topic\":\"AGENDA\",\"period\":\"THIS_WEEK_MON\"}")
            .replace("#2", "{\"topic\":\"ATTENDANCE\",\"period\":\"THIS_MONTH\"}"));
        assertBlocked(V4);
        assertCalls(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[\"me-pt\"]", "[\"../admin\"]", "[\"pt-propose\",\"pt-propose\"]", "[1]",
        "[\"pt-propose\",\"pt-change\",\"member-code\",\"helper-ask\"]"})
    void onlyOneToThreePublicTrainerGuidesMayBeNamed(String guides) throws Exception {
        send(V3, plan("STEPS", GUIDE));
        assertBlocked(V4_GUIDE.replace("[\"pt-propose\"]", guides));
        assertCalls(1);
    }

    // ---------------------------------------------------------------- 재시도, 재진입, 다른 경로

    @Test
    void aFailedSecondStageIsNeverRetried() throws Exception {
        send(V3, CHOSEN);
        assertThatThrownBy(() -> interceptor.intercept(post("/coach-plan"), bytes(V4), timeout()))
            .isInstanceOf(SocketTimeoutException.class);
        assertBlocked(V4);
        verify(budget, times(2)).reserve(any(), any(), any());
        verify(budget).settle(any(), eq("UNKNOWN"), any(), any());
    }

    @Test
    void aRefusedCountOrBudgetSpendsThePermitWithoutSending() throws Exception {
        send(V3, CHOSEN);
        when(gate.reserveCall(any())).thenThrow(PaidAiException.limitReached(60)).thenReturn("token");
        assertThatThrownBy(() -> send(V4, "{}")).isInstanceOf(PaidAiException.class);
        assertBlocked(V4);

        incoming();
        send(V3, CHOSEN);
        when(budget.reserve(any(), any(), any())).thenThrow(new IllegalStateException("limit"));
        assertBlocked(V4);
        assertBlocked(V4);
        assertThat(bodies).containsExactly(V3, V3);
    }

    @Test
    void theSecondReservationMustDifferFromTheFirst() throws Exception {
        BudgetHold same = hold(UUID.randomUUID().toString());
        when(budget.reserve(any(), any(), any())).thenReturn(same);
        send(V3, CHOSEN);
        assertBlocked(V4);
        assertThat(bodies).containsExactly(V3);
    }

    @Test
    void neitherStageCanStartAnotherCallWhileItIsRunning() throws Exception {
        interceptor.intercept(post("/coach-plan"), bytes(V3), (request, body) -> {
            assertBlocked(V4);
            return answering(200, "SETTLED", CHOSEN).execute(request, body);
        });
        interceptor.intercept(post("/coach-plan"), bytes(V4), (request, body) -> {
            assertBlocked(V4);
            return answering(200, "SETTLED", "{}").execute(request, body);
        });
        assertCalls(2);
    }

    @Test
    void otherPaidRoutesNeverMixWithTheStages() throws Exception {
        send(V3, CHOSEN);
        for (String path : List.of("/parse-diet", "/parse-log", "/generate-routine", "/supplement-chat", "/stt")) {
            assertBlocked(path, V4);
        }
        assertBlocked(V4);

        incoming();
        interceptor.intercept(post("/parse-diet"), bytes(V3), answering(200, "SETTLED", CHOSEN));
        assertBlocked(V4);
        assertCalls(2);
    }

    // ---------------------------------------------------------------- 요청과 로그인

    @Test
    void thePermitBelongsToOneLoginAndOneIncomingRequest() throws Exception {
        send(V3, CHOSEN);
        login();
        assertBlocked(V4);

        incoming();
        send(V3, CHOSEN);
        incoming();
        assertBlocked(V4);

        SecurityContextHolder.clearContext();
        send(V3, CHOSEN);
        assertBlocked(V4);

        RequestContextHolder.resetRequestAttributes();
        login();
        send(V3, CHOSEN);
        assertBlocked(V4);
        assertCalls(4);
    }

    @Test
    void aTransactionBlocksTheSecondStageAndSpendsThePermit() throws Exception {
        send(V3, CHOSEN);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertBlocked(V4);
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertBlocked(V4);
        assertCalls(1);
    }

    // ---------------------------------------------------------------- 도구

    private ClientHttpResponse send(String body, String answer) throws IOException {
        return interceptor.intercept(post("/coach-plan"), bytes(body), answering(200, "SETTLED", answer));
    }

    private void assertBlocked(String body) {
        assertBlocked("/coach-plan", body);
    }

    private void assertBlocked(String path, String body) {
        int before = bodies.size();
        assertThatThrownBy(() -> interceptor.intercept(post(path), bytes(body), answering(200, "SETTLED", "{}")))
            .isInstanceOfSatisfying(PaidAiException.class,
                e -> assertThat(e.getStatus().value()).isEqualTo(503));
        assertThat(bodies).hasSize(before);
    }

    /** 막힌 시도는 횟수와 금액에도 닿지 않는다. */
    private void assertCalls(int calls) {
        verify(gate, times(calls)).reserveCall(any());
        verify(budget, times(calls)).reserve(any(), any(), any());
    }

    private ClientHttpRequestExecution answering(int status, String usage, String answer) {
        return (request, body) -> {
            bodies.add(new String(body, StandardCharsets.UTF_8));
            String reservation = request.getHeaders().getFirst("X-Fitcore-Reservation-Id");
            reservations.add(reservation);
            var response = new MockClientHttpResponse(bytes(answer), status);
            response.getHeaders().set("X-Fitcore-Reservation-Id", reservation);
            response.getHeaders().set("X-Fitcore-Usage", usage);
            if (!"UNUSED".equals(usage)) {
                response.getHeaders().set("X-Fitcore-Input-Tokens", "10");
                response.getHeaders().set("X-Fitcore-Output-Tokens", "20");
            }
            return response;
        };
    }

    private static ClientHttpRequestExecution timeout() {
        return (request, body) -> {
            throw new SocketTimeoutException("read");
        };
    }

    private static String plan(String template, String... calls) {
        return "{\"version\":3,\"toolCalls\":[" + String.join(",", calls) + "],\"template\":\"" + template + "\"}";
    }

    private static BudgetHold hold(String reservation) {
        return new BudgetHold(reservation, "synthetic-model", 1000, 200);
    }

    private static MockClientHttpRequest post(String path) {
        return new MockClientHttpRequest(HttpMethod.POST, URI.create("http://ai.test/api/ai" + path));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void incoming() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    private static void login() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken("synthetic", null, List.of()));
    }
}
