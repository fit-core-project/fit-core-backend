package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.domain.trainer.paid.PaidAiRoute;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 실제 PaidAiInterceptor 를 거쳐 가짜 AI 서버로 보낸다. 네트워크와 DB 는 쓰지 않는다. */
@ExtendWith(OutputCaptureExtension.class)
class CoachIntentPlannerTest {
    private static final String TRAINER = "synthetic-trainer";
    private static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final String RESERVATION = "11111111-2222-4333-8444-555555555555";
    private static final List<String> CONCEPTS = List.of("BENCH", "TREND");
    private static final List<String> CANDIDATES = List.of("BENCH_TREND", "PLATEAU");
    private static final String CHOSEN = answer("BENCH_TREND");

    private final PaidAiGate gate = mock(PaidAiGate.class);
    private final AiBudgetService budget = mock(AiBudgetService.class);
    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final RestClient.Builder http = RestClient.builder().baseUrl("http://ai.test/api/ai")
        .requestInterceptor(new PaidAiInterceptor(gate,
            new StaticListableBeanFactory(Map.of("budget", budget)).getBeanProvider(AiBudgetService.class)));
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final CoachIntentPlanner planner = planner(true);

    @BeforeEach
    void setUp() {
        when(securityUtils.getCurrentUserId()).thenReturn(TRAINER);
        when(access.epoch(TRAINER)).thenReturn(3L);
        when(access.sameEpoch(TRAINER, 3L)).thenReturn(true);
        when(gate.reserveCall(PaidAiRoute.COACH_PLAN)).thenReturn(TOKEN);
        when(budget.reserve(anyString(), eq("MEMBER"), eq("WORKOUT")))
            .thenReturn(new BudgetHold(RESERVATION, "synthetic-model", 32_768, 1_536));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void onlyFixedWordsLeaveInAFixedOrderUnderOneReservation() {
        server.expect(requestTo("http://ai.test/api/ai/coach-plan")).andExpect(method(HttpMethod.POST))
            .andExpect(header("X-Fitcore-Internal-Token", TOKEN))
            .andExpect(header("X-Fitcore-Reservation-Id", RESERVATION))
            .andExpect(header("X-Fitcore-Model", "synthetic-model"))
            .andExpect(header("X-Fitcore-Max-Input", "32768"))
            .andExpect(header("X-Fitcore-Max-Output", "1536"))
            .andExpect(content().string(
                "{\"version\":1,\"concepts\":[\"BENCH\",\"TREND\"],\"candidates\":[\"BENCH_TREND\",\"PLATEAU\"]}"))
            .andRespond(answered(answer("PLATEAU")));

        assertThat(planner.select(List.of("TREND", "BENCH", "TREND"),
            List.of("PLATEAU", "UNKNOWN", "BENCH_TREND", "PLATEAU"))).isEqualTo("PLATEAU");

        server.verify();
        verify(gate).reserveCall(PaidAiRoute.COACH_PLAN);
        verify(budget).reserve(anyString(), eq("MEMBER"), eq("WORKOUT"));
        verify(budget).settle(RESERVATION, "SETTLED", 200, 10);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GUIDE", "PT_BALANCE", "PT_UNSCHEDULED", "INACTIVE", "AGENDA", "ATTENDANCE",
        "WORKOUT_DATES", "BENCH_TREND", "PLATEAU", "CALORIE_DEFICIT", "PROTEIN_GOAL", "BODY_TREND"})
    void everyContractToolCanBeChosenFromEveryConcept(String tool) {
        respond(answered(answer(tool)));

        assertThat(planner.select(List.of("PT", "REMAINING", "SCHEDULE", "UNBOOKED", "WORKOUT", "INACTIVE",
                "ATTENDANCE", "BENCH", "TREND", "PLATEAU", "ENERGY", "DEFICIT", "PROTEIN", "TARGET", "BODY", "GUIDE"),
            List.of("GUIDE", "UNKNOWN", "PT_BALANCE", "PT_UNSCHEDULED", "INACTIVE", "AGENDA", "ATTENDANCE",
                "WORKOUT_DATES", "BENCH_TREND", "PLATEAU", "CALORIE_DEFICIT", "PROTEIN_GOAL", "BODY_TREND")))
            .isEqualTo(tool);
    }

    static Stream<List<String>> notOnlyFixedWords() {
        return Stream.of(null, List.of(), Arrays.asList("BENCH", null), List.of("BENCH", "합성회원 벤치 늘었어?"),
            List.of("bench"), List.of("BENCH "), List.of("BENCH", "11111111-2222-4333-8444-555555555555"),
            List.of("BENCH\",\"x\":\"y"), List.of("SELECT"));
    }

    @ParameterizedTest
    @MethodSource("notOnlyFixedWords")
    void anythingElseIsNeverSentCountedOrLogged(List<String> values, CapturedOutput output) {
        assertThat(planner.select(values, CANDIDATES)).isNull();
        assertThat(planner.select(CONCEPTS, values)).isNull();

        verifyNoInteractions(gate, budget);
        assertThat(output).doesNotContain("합성회원", "11111111-2222");
    }

    @Test
    void conceptAndTopicNamesAreNotInterchangeableAndUnknownAloneIsNotATool() {
        assertThat(planner.select(List.of("BENCH_TREND"), CANDIDATES)).isNull();
        assertThat(planner.select(CONCEPTS, List.of("BENCH"))).isNull();
        assertThat(planner.select(CONCEPTS, List.of("UNKNOWN"))).isNull();

        verifyNoInteractions(gate, budget);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "\"BENCH_TREND\"", "BENCH_TREND",
        "{\"version\":1,\"toolCalls\":[]}",
        "{\"version\":1,\"toolCalls\":null}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"GUIDE\",\"arguments\":{}}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"bench_trend\",\"arguments\":{}}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":[\"BENCH_TREND\"],\"arguments\":{}}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"BENCH_TREND\"}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":\"{}\"}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":{\"linkId\":\"x\"}}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":{}},"
            + "{\"name\":\"PLATEAU\",\"arguments\":{}}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"PLATEAU\",\"name\":\"BENCH_TREND\",\"arguments\":{}}]}",
        "{\"version\":2,\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":{}}]}",
        "{\"version\":\"1\",\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":{}}]}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":{}}],\"text\":\"x\"}",
        "{\"version\":1,\"toolCalls\":[{\"name\":\"BENCH_TREND\",\"arguments\":{}}]} {}"
    })
    void onlyOneExactToolCallFromTheCandidatesIsASelection(String body) {
        respond(answered(body));

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();
    }

    @Test
    void anOversizedAnswerIsDiscarded() {
        respond(answered(CHOSEN + " ".repeat(1024)));

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();
    }

    /** 모델을 부르지 않았거나 이번 호출의 영수증이 아니면 AI 가 골랐다고 할 수 없다. */
    @ParameterizedTest
    @CsvSource({RESERVATION + ", UNUSED", RESERVATION + ", UNKNOWN", RESERVATION + ", ", ", SETTLED",
        "99999999-2222-4333-8444-555555555555, SETTLED"})
    void aToolWithoutAReceiptForThisCallIsNotASelection(String reservation, String usage) {
        HttpHeaders headers = new HttpHeaders();
        if (reservation != null) headers.set("X-Fitcore-Reservation-Id", reservation);
        if (usage != null) headers.set("X-Fitcore-Usage", usage);
        respond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).headers(headers).body(CHOSEN));

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 302, 401, 404, 429, 500, 503})
    void anyOtherStatusIsRefusedAndNotRetried(int status) {
        respond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_JSON).headers(receipt())
            .body(CHOSEN));

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        server.verify();
        verify(budget).reserve(any(), any(), any());
    }

    @Test
    void aTimeoutIsRefusedAndKeepsTheHold(CapturedOutput output) {
        respond(withException(new SocketTimeoutException("private detail")));

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
        assertThat(output).doesNotContain("private detail", "ai.test", TOKEN);
    }

    @Test
    void refusedCountOrBudgetSendsNothing() {
        when(budget.reserve(any(), any(), any())).thenThrow(new IllegalStateException("limit"));
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        when(gate.reserveCall(any())).thenThrow(new IllegalStateException("limit"));
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        verify(budget).reserve(any(), any(), any());
        verify(budget, never()).settle(any(), any(), any(), any());
        server.verify(); // 기대한 요청이 없으므로 보냈다면 위에서 실패한다.
    }

    @Test
    void nothingIsReservedInsideATransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        verifyNoInteractions(gate, budget);
    }

    @Test
    void onlyAnActiveTrainerOutsideTheSandboxReachesThePaidPath() {
        doThrow(new IllegalStateException("denied")).when(access).requireTrainer(TRAINER);
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        when(securityUtils.getCurrentUserId()).thenThrow(new IllegalStateException("Authentication is missing."));
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        // 합성 계정의 역할 확인은 통과하는 상태다.
        TrainerAccess persona = mock(TrainerAccess.class);
        SecurityUtils personaLogin = mock(SecurityUtils.class);
        when(personaLogin.getCurrentUserId()).thenReturn(TRAINER);
        when(persona.sameEpoch(eq(TRAINER), anyLong())).thenReturn(true);
        SandboxPrincipal sandbox = new SandboxPrincipal(mock(UserProfileEntity.class), "synthetic-owner");
        SecurityContextHolder.getContext()
            .setAuthentication(new UsernamePasswordAuthenticationToken(sandbox, null, List.of()));
        assertThat(new CoachIntentPlanner(http.build(), personaLogin, persona, true).select(CONCEPTS, CANDIDATES))
            .isNull();

        verifyNoInteractions(gate, budget);
    }

    @Test
    void aTrainerSuspendedDuringTheCallGetsNoSelection() {
        when(access.sameEpoch(TRAINER, 3L)).thenReturn(false);
        respond(answered(CHOSEN));

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        verify(budget).settle(RESERVATION, "SETTLED", 200, 10);
    }

    @Test
    void theBeanNeedsBothTrainerFlagsAndStaysOffUntilItsOwnSwitchIsOn() {
        assertThat(planner(false).select(CONCEPTS, CANDIDATES)).isNull();
        verifyNoInteractions(gate, budget, access);

        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(CoachIntentPlanner.class)
            .withBean(RestClient.class, http::build).withBean(SecurityUtils.class, () -> securityUtils)
            .withBean(TrainerAccess.class, () -> access);
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(CoachIntentPlanner.class));
        runner.withPropertyValues("fit.trainer.enabled=true")
            .run(ctx -> assertThat(ctx).doesNotHaveBean(CoachIntentPlanner.class));
        runner.withPropertyValues("fit.trainer.help.enabled=true")
            .run(ctx -> assertThat(ctx).doesNotHaveBean(CoachIntentPlanner.class));
        runner = runner.withPropertyValues("fit.trainer.enabled=true", "fit.trainer.help.enabled=true");
        runner.run(ctx -> assertThat(enabled(ctx.getBean(CoachIntentPlanner.class))).isFalse());
        runner.withPropertyValues("fit.trainer.help.planner-enabled=true")
            .run(ctx -> assertThat(enabled(ctx.getBean(CoachIntentPlanner.class))).isTrue());
    }

    private static boolean enabled(CoachIntentPlanner bean) {
        return Boolean.TRUE.equals(ReflectionTestUtils.getField(bean, "enabled"));
    }

    private CoachIntentPlanner planner(boolean enabled) {
        return new CoachIntentPlanner(http.build(), securityUtils, access, enabled);
    }

    private void respond(ResponseCreator response) {
        server.expect(requestTo("http://ai.test/api/ai/coach-plan")).andRespond(response);
    }

    private static ResponseCreator answered(String body) {
        return withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).headers(receipt()).body(body);
    }

    private static HttpHeaders receipt() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Fitcore-Reservation-Id", RESERVATION);
        headers.set("X-Fitcore-Usage", "SETTLED");
        headers.set("X-Fitcore-Input-Tokens", "200");
        headers.set("X-Fitcore-Output-Tokens", "10");
        return headers;
    }

    private static String answer(String tool) {
        return "{\"version\":1,\"toolCalls\":[{\"name\":\"" + tool + "\",\"arguments\":{}}]}";
    }
}
