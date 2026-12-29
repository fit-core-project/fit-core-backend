package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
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
import com.fitcore.api.domain.trainer.inquiry.CoachAskRequest.Context;
import com.fitcore.api.domain.trainer.inquiry.CoachFirstPlanner.Plan;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Day;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntentPlanner.Tool;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.domain.trainer.paid.PaidAiRoute;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 실제 PaidAiInterceptor 를 거쳐 가짜 AI 서버로 보낸다. 네트워크와 DB 는 쓰지 않고, 이름과 번호는 모두 지어낸 것이다. */
@ExtendWith(OutputCaptureExtension.class)
class CoachFirstPlannerTest {
    private static final String TRAINER = "synthetic-trainer";
    private static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final String RESERVATION = "11111111-2222-4333-8444-555555555555";
    private static final String QUESTION = "이번 달 출석률 알려줘";
    private static final String CHOSEN = answer("DIRECT", call("ATTENDANCE", "THIS_MONTH"));
    private static final Plan REFUSED = new Plan(List.of(), "CLARIFY");

    private final PaidAiGate gate = mock(PaidAiGate.class);
    private final AiBudgetService budget = mock(AiBudgetService.class);
    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final RestClient.Builder http = RestClient.builder().baseUrl("http://ai.test/api/ai")
        .requestInterceptor(new PaidAiInterceptor(gate,
            new StaticListableBeanFactory(Map.of("budget", budget)).getBeanProvider(AiBudgetService.class)));
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final CoachFirstPlanner planner = planner(true, true);

    @BeforeEach
    void setUp() {
        when(securityUtils.getCurrentUserId()).thenReturn(TRAINER);
        when(access.epoch(TRAINER)).thenReturn(3L);
        when(access.sameEpoch(TRAINER, 3L)).thenReturn(true);
        when(gate.reserveCall(PaidAiRoute.COACH_PLAN)).thenReturn(TOKEN);
        AdmissionFixture.admitWithoutCredits(gate);
        when(budget.reserve(anyString(), eq("MEMBER"), eq("WORKOUT")))
            .thenReturn(new BudgetHold(RESERVATION, "synthetic-model", 32_768, 1_536));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    // ---------------------------------------------------------------- 보내는 것

    @Test
    void theExactV3BodyLeavesOnceUnderOneSettledReservation(CapturedOutput output) {
        server.expect(requestTo("http://ai.test/api/ai/coach-plan")).andExpect(method(HttpMethod.POST))
            .andExpect(header("X-Fitcore-Internal-Token", TOKEN)).andExpect(header("X-Fitcore-Reservation-Id", RESERVATION))
            .andExpect(content().string("{\"version\":3,\"terms\":" + json(CoachLexemes.read(QUESTION))
                + ",\"selected\":true,\"topic\":\"AGENDA\",\"period\":\"NEXT_WEEK_MON\",\"history\":["
                + "{\"topic\":\"BODY_TREND\",\"period\":\"LAST_3_MONTHS\"},{\"topic\":\"AGENDA\",\"period\":\"NEXT_WEEK_MON\"}]}"))
            .andRespond(answered(answer("COMPARE", call("ATTENDANCE", "THIS_MONTH"), call("ATTENDANCE", "LAST_MONTH"))));

        assertThat(planner.plan(QUESTION, true, Topic.AGENDA, Day.NEXT_WEEK_MON,
            List.of(new Context("BODY_TREND", "LAST_3_MONTHS"), new Context("AGENDA", "NEXT_WEEK_MON"))))
            .isEqualTo(new Plan(List.of(new Tool(Topic.ATTENDANCE, Period.THIS_MONTH),
                new Tool(Topic.ATTENDANCE, Period.LAST_MONTH)), "COMPARE"));

        server.verify();
        verify(gate).reserveCall(PaidAiRoute.COACH_PLAN);
        verify(budget).settle(RESERVATION, "SETTLED", 200, 10);
        assertThat(output).contains("event=coach_first_plan branch=EXACT terms=", "history=2 calls=2")
            .doesNotContain("출석", TRAINER, TOKEN, RESERVATION, "BODY_TREND");
    }

    @Test
    void theLastAnswerFillsAMissingContextAndNothingBeforeIsUnknownToday() {
        server.expect(content().string(org.hamcrest.Matchers.containsString(
            "\"topic\":\"PLATEAU\",\"period\":\"THIS_MONTH\",\"history\":[{"))).andRespond(answered(CHOSEN));
        assertThat(planner.plan(QUESTION, true, null, null, List.of(new Context("PLATEAU", "THIS_MONTH")))).isNotNull();
        server.reset();
        server.expect(content().string(org.hamcrest.Matchers.containsString(
            "\"selected\":false,\"topic\":\"UNKNOWN\",\"period\":\"TODAY\",\"history\":[]}"))).andRespond(answered(CHOSEN));
        assertThat(planner.plan(QUESTION, false, null, null, null)).isNotNull();
        server.verify();
    }

    static Stream<List<Context>> outsideTheContract() {
        return Stream.of(Collections.nCopies(4, new Context("AGENDA", "TODAY")), List.of(new Context("UNKNOWN", "TODAY")),
            List.of(new Context("AGENDA", "DEFAULT")), List.of(new Context("합성회원", "TODAY")),
            List.of(new Context("ATTENDANCE", "THIS_WEEK_MON")), List.of(new Context(null, null)),
            Collections.singletonList(null));
    }

    @ParameterizedTest
    @MethodSource("outsideTheContract")
    void historyOutsideTheContractIsNeverSentCountedOrLogged(List<Context> history, CapturedOutput output) {
        assertThat(planner.plan(QUESTION, true, null, null, history)).isNull();

        verifyNoInteractions(gate, budget);
        assertThat(output).contains("branch=UNAVAILABLE").doesNotContain("합성회원");
    }

    // ---------------------------------------------------------------- 모르는 말이 섞인 질문

    /** 오른쪽은 보내는 낱말 전부다. 순서, 부정, 비교가 남고 말하지 않은 주장은 없어야 한다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "솔직히 이번 달 출석률 자세히 알려줘 | 이번달 출석률 알려줘",
        "야근이 많아서 운동 쉬었다는데 이번 주 수업 몇 번 남았어? | 운동 쉬다 이번주 수업 몇번 남았어",
        "기분이 안 좋다는데 최근 운동 언제 했어 | 최근 운동 언제 하다",
        "기분이 좋지 않아서 운동 쉬었는데 이번 주 수업 언제야 | 운동 쉬다 이번주 수업 언제",
        "체중 빼고 단백질 목표 알려줘 | 체중 제외 단백질 목표 알려줘",
        "체중 빼고 있는데 단백질 목표 챙겼어? | 체중 감량 있다 단백질 목표 채우다",
        "회식이 많아서 식단 망가졌다는데 이번 주 칼로리 어때요 | 식단 이번주 칼로리 어때",
        "단백질 챙기지 않은 날짜 알려줘 | 단백질 안 채우다 날짜 알려줘",
        "이번 주 단백질 목표 못 챙긴 날 있어? | 이번주 단백질 목표 못 채우다 날짜 있다",
        "지난달보다 이번 달 출석이 좋아졌는지 나빠졌는지 비교해줘 | 지난달 보다 이번달 출석 개선 부진 비교 해줘",
        "평소보다 출석 늘었어? | 평균 보다 출석 늘었어",
        "출석은 꾸준한데 벤치 무게가 안 올라가네 정체야? | 출석 계속 벤치 무게 안 오르다 정체",
        "수업 옮겨줘야 하는데 다음 주 일정 어때 | 수업 변경 하다 다음주 일정 어때",
        "출석률 솔직히 어때? 체중 추이는? | 출석률 어때 그리고 체중 추이"
    })
    void colloquialQuestionsKeepTheirOrderNegationAndComparison(String question, String expected) {
        // The integrated lexicon may now also handle a previously unseen phrase. Verify its ordered semantic projection.
        assertThat(CoachFirstPlanner.project(question, false)).containsExactly(expected.split(" "));
    }

    /** 빼면 누구의 무엇을 언제 묻는지가 달라지는 말이 있으면 일부만 보내지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"김가상 회원 다음 주 PT", "가상이가 이번 주 수업 언제야", "박가명 출석률 알려줘", "나래님한테 잡힌 수업 알려줘",
        "휴대폰 010-0000-9988 수업", "합성회원@example.test 출석", "체중 77.8kg 넘었어?", "단백질 72그램 먹었어?", "수업 세 번 넘게 빠졌어?",
        "허리 협착증 운동", "정비소 예약 언제야", "저녁에 수업 있어?", "작년 출석률 알려줘", "무릎 아픈 회원 출석률", "작심삼일보다 출석 좋아?",
        "혈압이랑 체중 알려줘", "11111111-2222-4333-8444-555555555555 출석", "강아지 사료 추천해줘", "솔직히 알려줘", "수업 漢字 알려줘", "", " "})
    void aWordThatDecidesTheQuestionIsNeverSilentlyDropped(String question) {
        assertThat(CoachFirstPlanner.project(question, true)).isEmpty();
        assertThat(planner.plan(question, true, null, null, List.of())).isNull();
        verifyNoInteractions(gate, budget);
    }

    @Test
    void aBarePeriodNeedsAnEarlierAnswer() {
        String question = "솔직히 이번 달은?";
        assertThat(CoachFirstPlanner.project(question, false)).isEmpty();
        assertThat(CoachFirstPlanner.project(question, true)).contains("이번달");
    }

    @Test
    void everyMeaningIsWrittenInTheSharedVocabulary() throws IOException {
        List<String> shared;
        try (var in = getClass().getResourceAsStream("/coach_terms.txt")) {
            shared = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip).toList();
        }
        for (String field : List.of("NOUNS", "VERBS")) {
            Map<?, ?> meanings = (Map<?, ?>) ReflectionTestUtils.getField(CoachFirstPlanner.class, field);
            meanings.values().forEach(terms -> assertThat(shared).containsAll(asStrings(terms)));
        }
        for (String field : List.of("LACKING", "PLAIN")) {
            Map<?, ?> concepts = (Map<?, ?>) ReflectionTestUtils.getField(CoachFirstPlanner.class, field);
            concepts.values().forEach(term -> assertThat(shared).contains((String) term));
        }
        for (String field : List.of("SUBJECTS", "PERIODS", "PEOPLE", "JOINS", "WEIGHED")) {
            assertThat(shared).containsAll(asStrings(ReflectionTestUtils.getField(CoachFirstPlanner.class, field)));
        }
        assertThat(shared).contains("안", "못", "하다", "보다", "부터", "까지", "감량");
    }

    @Test
    void aProjectedQuestionSendsOnlySharedWords(CapturedOutput output) {
        String question = "야근이 많아서 운동 쉬었다는데 이번 주 수업 몇 번 남았어?";
        server.expect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("야근"))))
            .andRespond(answered(answer("DIRECT", call("PT_BALANCE", "DEFAULT"))));

        assertThat(planner.plan(question, true, null, null, List.of()))
            .isEqualTo(new Plan(List.of(new Tool(Topic.PT_BALANCE, null)), "DIRECT"));

        server.verify();
        assertThat(output).contains("branch=PROJECTED").doesNotContain("야근", "수업");
    }

    // ---------------------------------------------------------------- 받는 것

    static Stream<String> brokenAnswers() {
        String agenda = call("AGENDA", "TODAY");
        return Stream.of("", "null", "[]", "not json",
            answer("CLARIFY", call("UNKNOWN", "DEFAULT")), answer("DIRECT", call("UNKNOWN", "DEFAULT")), answer("CLARIFY", agenda),
            answer("DIRECT"), answer("direct", agenda), answer("OTHER", agenda),
            answer("SUMMARY", agenda, call("UNKNOWN", "DEFAULT")), answer("SUMMARY", agenda, agenda),
            answer("COMPARE", agenda, call("AGENDA", "DEFAULT")),
            answer("SUMMARY", agenda, call("ATTENDANCE", "TODAY"), call("PLATEAU", "TODAY"), call("BODY_TREND", "TODAY")),
            answer("DIRECT", call("ATTENDANCE", "THIS_WEEK_MON")), answer("DIRECT", call("LOW_ATTENDANCE", "NEXT_WEEK")),
            answer("DIRECT", call("ADMIN", "TODAY")), answer("DIRECT", call("AGENDA", "LAST_YEAR")),
            answer("DIRECT", "{\"name\":\"AGENDA\",\"arguments\":{}}"),
            answer("DIRECT", "{\"name\":\"AGENDA\",\"arguments\":{\"period\":\"TODAY\",\"linkId\":\"x\"}}"),
            answer("DIRECT", "{\"name\":\"AGENDA\",\"arguments\":{\"period\":null}}"),
            answer("DIRECT", "{\"name\":\"AGENDA\",\"name\":\"AGENDA\",\"arguments\":{\"period\":\"TODAY\"}}"),
            answer("DIRECT", agenda).replace("\"version\":3", "\"version\":2"),
            answer("DIRECT", agenda).replace("\"version\":3", "\"version\":\"3\""),
            answer("DIRECT", agenda).replace("\"version\":3", "\"version\":3.0"),
            answer("DIRECT", agenda).replace(",\"template\":\"DIRECT\"", ""),
            answer("DIRECT", agenda).replace("}]", "}],\"text\":\"x\""),
            answer("DIRECT", agenda) + " {}", answer("DIRECT", agenda) + " ".repeat(1024));
    }

    @ParameterizedTest
    @MethodSource("brokenAnswers")
    void refusalsAndAnythingOutsideTheContractRunNoTool(String body) {
        respond(answered(body));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isEqualTo(REFUSED);
    }

    @ParameterizedTest
    @CsvSource({RESERVATION + ", UNUSED", RESERVATION + ", UNKNOWN", RESERVATION + ", ", ", SETTLED",
        "99999999-2222-4333-8444-555555555555, SETTLED"})
    void withoutAReceiptForThisCallThereIsNoPlan(String reservation, String usage) {
        HttpHeaders headers = new HttpHeaders();
        if (reservation != null) headers.set("X-Fitcore-Reservation-Id", reservation);
        if (usage != null) headers.set("X-Fitcore-Usage", usage);
        respond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).headers(headers).body(CHOSEN));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 302, 401, 404, 422, 429, 500, 503})
    void anyOtherStatusIsUnavailableAndNotRetried(int status) {
        respond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_JSON).headers(receipt()).body(CHOSEN));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
        server.verify();
        verify(budget).reserve(any(), any(), any());
    }

    @Test
    void aTimeoutKeepsTheHoldAndLogsNoDetail(CapturedOutput output) {
        respond(withException(new SocketTimeoutException("private detail")));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
        assertThat(output).contains("branch=UNAVAILABLE").doesNotContain("private detail", "ai.test", TOKEN);
    }

    // ---------------------------------------------------------------- 권한과 예산

    @Test
    void refusedCountBudgetOrTransactionSendsNothing() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
        verifyNoInteractions(gate, budget);
        TransactionSynchronizationManager.setActualTransactionActive(false);

        when(budget.reserve(any(), any(), any())).thenThrow(new IllegalStateException("limit"));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
        when(gate.reserveCall(any())).thenThrow(new IllegalStateException("limit"));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
        verify(budget, never()).settle(any(), any(), any(), any());
        server.verify(); // 기대한 요청이 없으므로 보냈다면 위에서 실패한다.
    }

    @Test
    void onlyAnActiveTrainerOrTheOwnersOwnPersonaReachesThePaidPath() {
        UserProfileEntity persona = mock(UserProfileEntity.class);
        when(persona.getSandboxOwnerId()).thenReturn("another-owner");
        SandboxPrincipal foreign = mock(SandboxPrincipal.class);
        when(foreign.getOwnerId()).thenReturn("owner");
        when(foreign.getUser()).thenReturn(persona);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(foreign, null, List.of()));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isEqualTo(REFUSED);

        doThrow(new IllegalStateException("denied")).when(access).requireTrainer(TRAINER);
        assertThat(planner.plan(QUESTION, true, null, null, null)).isNull();
        verifyNoInteractions(gate, budget);
    }

    @Test
    void aTrainerSuspendedDuringTheCallGetsNoTool() {
        when(access.sameEpoch(TRAINER, 3L)).thenReturn(false);
        respond(answered(CHOSEN));
        assertThat(planner.plan(QUESTION, true, null, null, null)).isEqualTo(REFUSED);
        verify(budget).settle(RESERVATION, "SETTLED", 200, 10);
    }

    @Test
    void itStaysOffUnlessBothPlannerSwitchesAreOn() {
        assertThat(planner(true, false).plan(QUESTION, true, null, null, null)).isNull();
        assertThat(planner(false, true).plan(QUESTION, true, null, null, null)).isNull();
        verifyNoInteractions(gate, budget, access);

        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(CoachFirstPlanner.class)
            .withBean(RestClient.class, http::build).withBean(SecurityUtils.class, () -> securityUtils)
            .withBean(TrainerAccess.class, () -> access);
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(CoachFirstPlanner.class));
        runner = runner.withPropertyValues("fit.trainer.enabled=true", "fit.trainer.help.enabled=true",
            "fit.trainer.help.planner-enabled=true");
        runner.run(ctx -> assertThat(enabled(ctx.getBean(CoachFirstPlanner.class))).isFalse());
        runner.withPropertyValues("fit.trainer.help.first-enabled=true")
            .run(ctx -> assertThat(enabled(ctx.getBean(CoachFirstPlanner.class))).isTrue());
    }

    private static boolean enabled(CoachFirstPlanner bean) {
        return Boolean.TRUE.equals(ReflectionTestUtils.getField(bean, "enabled"));
    }

    private CoachFirstPlanner planner(boolean plannerEnabled, boolean firstEnabled) {
        return new CoachFirstPlanner(http.build(), securityUtils, access, plannerEnabled, firstEnabled);
    }

    private void respond(ResponseCreator response) {
        server.expect(requestTo("http://ai.test/api/ai/coach-plan")).andRespond(response);
    }

    private static List<String> asStrings(Object values) {
        return ((java.util.Collection<?>) values).stream().map(String.class::cast).toList();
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

    private static String call(String name, String period) {
        return "{\"name\":\"" + name + "\",\"arguments\":{\"period\":\"" + period + "\"}}";
    }

    private static String answer(String template, String... calls) {
        return "{\"version\":3,\"toolCalls\":[" + String.join(",", calls) + "],\"template\":\"" + template + "\"}";
    }

    private static String json(List<String> values) {
        return "[\"" + String.join("\",\"", values) + "\"]";
    }
}

