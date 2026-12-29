package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 실제 PaidAiInterceptor 를 거쳐 가짜 AI 서버로 v3 과 v4 를 차례로 보낸다. 네트워크와 DB 는 쓰지 않는다. */
@ExtendWith(OutputCaptureExtension.class)
class CoachCompositionTest {
    private static final String TRAINER = "synthetic-trainer";
    private static final CoachAskResponse AGENDA = part("AGENDA", "THIS_WEEK", "LOCAL", "이번 주 확정 일정은 3건이에요.",
        new Source("PT 캘린더", "/pt-calendar"));
    private static final CoachAskResponse ATTENDANCE = part("ATTENDANCE", "THIS_MONTH", "LOCAL", "출석률은 75%예요.",
        new Source("PT 수업 관리", "/pt-calendar"));
    private static final CoachAskResponse GUIDE = part("GUIDE", "TODAY", "GUIDE", "'PT 일정 제안하기' 안내예요.\n1. 날짜를 골라요.",
        new Source("PT 일정 제안하기", "/trainer/help#guide-pt-propose"), new Source("화면 열기", "/pt-calendar"));
    private static final String COMPOSED = "{\"version\":4,\"blocks\":[{\"slot\":0,\"heading\":\"먼저 살펴볼 수업 일정\"},"
        + "{\"slot\":1,\"heading\":\"이어서 볼 출석 현황 요약\"}],\"closing\":\"항목별로 조회 기간을 확인해 주세요.\"}";

    private final PaidAiGate gate = mock(PaidAiGate.class);
    private final AiBudgetService budget = mock(AiBudgetService.class);
    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final List<String> bodies = new ArrayList<>();
    private final List<String> reservations = new ArrayList<>();
    private String planned;
    private String composed = COMPOSED;
    private int status = 200;
    private String usage = "SETTLED";
    private String receiptId;
    private boolean timesOut;
    private Runnable duringCall = () -> { };

    private final RestClient client = RestClient.builder().baseUrl("http://ai.test/api/ai")
        .requestFactory((uri, method) -> new MockClientHttpRequest(method, uri) {
            @Override
            protected ClientHttpResponse executeInternal() throws IOException {
                return respond(this);
            }
        })
        .requestInterceptor(new PaidAiInterceptor(gate,
            new StaticListableBeanFactory(Map.of("budget", budget)).getBeanProvider(AiBudgetService.class)))
        .build();
    private final CoachComposition composition = new CoachComposition(client, securityUtils, access, true);

    @BeforeEach
    void setUp() {
        when(gate.reserveCall(any())).thenReturn("synthetic-internal-token-0123456789");
        AdmissionFixture.admitWithoutCredits(gate);
        when(budget.reserve(anyString(), anyString(), anyString())).thenAnswer(call ->
            new BudgetHold(UUID.randomUUID().toString(), "synthetic-model", 1000, 200));
        when(securityUtils.getCurrentUserId()).thenReturn(TRAINER);
        when(access.epoch(TRAINER)).thenReturn(7L);
        when(access.sameEpoch(TRAINER, 7L)).thenReturn(true);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(TRAINER, null, List.of()));
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 엮는 경우

    @Test
    void headingsFrameTheUnchangedAnswersAndOnlyNamesAreSent(CapturedOutput output) {
        plan(AGENDA, ATTENDANCE);
        CoachAskResponse fallback = joined(AGENDA, ATTENDANCE);

        CoachAskResponse result = composition.render("COMPARE", List.of(AGENDA, ATTENDANCE), fallback);

        assertThat(bodies.getLast()).isEqualTo("{\"version\":4,\"style\":\"COMPARE\",\"slots\":["
            + "{\"topic\":\"AGENDA\",\"period\":\"THIS_WEEK\"},{\"topic\":\"ATTENDANCE\",\"period\":\"THIS_MONTH\"}],"
            + "\"guides\":[]}");
        assertThat(result.answer()).isEqualTo("""
            먼저 살펴볼 수업 일정
            이번 주 확정 일정은 3건이에요.

            이어서 볼 출석 현황 요약
            출석률은 75%예요.

            항목별로 조회 기간을 확인해 주세요.""");
        assertThat(result).usingRecursiveComparison().ignoringFields("answer").isEqualTo(fallback);
        assertThat(bodies).hasSize(2);
        assertThat(reservations).hasSize(2).doesNotHaveDuplicates();
        verify(budget, times(2)).settle(any(), any(), any(), any());
        assertThat(output.getAll()).doesNotContain(TRAINER, "75%", "출석");
    }

    @Test
    void aGuideIsNamedByItsPublicSlugAndKeepsItsSources() {
        composed = "{\"version\":4,\"blocks\":[{\"slot\":0,\"heading\":\"사용 순서\"}],\"closing\":\"\"}";
        plan(GUIDE);

        CoachAskResponse result = composition.render("STEPS", List.of(GUIDE), GUIDE);

        assertThat(bodies.getLast()).isEqualTo("{\"version\":4,\"style\":\"STEPS\",\"slots\":["
            + "{\"topic\":\"GUIDE\",\"period\":\"TODAY\"}],\"guides\":[\"pt-propose\"]}");
        assertThat(result.answer()).isEqualTo("사용 순서\n" + GUIDE.answer());
        assertThat(result.sources()).isEqualTo(GUIDE.sources());
        assertThat(result.mode()).isEqualTo("GUIDE");
    }

    /** 이 서버가 낼 수 있는 주제와 기간이면 전송 단계의 검사도 통과해야 한다. */
    @Test
    void everySubjectAndPeriodTheServerCanAnswerIsAcceptedByBothSides() {
        List<Subject> subjects = Stream.<Subject>concat(Arrays.stream(Topic.values())
            .filter(topic -> topic != Topic.UNKNOWN && topic != Topic.GUIDE), Arrays.stream(CoachIntent.Ranking.values()))
            .toList();
        List<When> periods = Stream.<When>concat(Arrays.stream(CoachIntent.Period.values()),
            Arrays.stream(CoachIntent.Day.values())).toList();
        composed = "{}";
        int expected = 0;
        for (Subject subject : subjects) {
            for (When period : periods) {
                if (!subject.allows(period)) continue;
                CoachAskResponse one = part(subject.name(), period.name(), "LOCAL", "답 하나");
                CoachAskResponse other = part(subject == Topic.AGENDA ? "ATTENDANCE" : "AGENDA", "TODAY", "LOCAL", "답 둘");
                plan(one, other);
                composition.render("SUMMARY", List.of(one, other), joined(one, other));
                expected += 2;
                assertThat(bodies).as(subject + " " + period).hasSize(expected);
            }
        }
        assertThat(expected).isGreaterThan(200);
    }

    // ---------------------------------------------------------------- 부르지 않는 경우

    @Test
    void theSemanticFlagKeepsItClosedAndIsOffByDefault() {
        plan(AGENDA, ATTENDANCE);
        CoachAskResponse fallback = joined(AGENDA, ATTENDANCE);
        assertThat(new CoachComposition(client, securityUtils, access, false)
            .render("SUMMARY", List.of(AGENDA, ATTENDANCE), fallback)).isSameAs(fallback);
        assertThat(bodies).hasSize(1);

        var context = new ApplicationContextRunner().withBean(RestClient.class, () -> client)
            .withBean(SecurityUtils.class, () -> securityUtils).withBean(TrainerAccess.class, () -> access)
            .withUserConfiguration(CoachComposition.class);
        context.run(started -> assertThat(started).doesNotHaveBean(CoachComposition.class));
        context.withPropertyValues("fit.trainer.enabled=true", "fit.trainer.help.enabled=true").run(started -> {
            assertThat(started.getBean(CoachComposition.class)
                .render("SUMMARY", List.of(AGENDA, ATTENDANCE), fallback)).isSameAs(fallback);
            assertThat(bodies).hasSize(1);
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"DIRECT", "CLARIFY", "summary", "", "표로 정리"})
    void aTemplateWithoutACompositionStyleIsAnsweredLocally(String template) {
        plan(AGENDA, ATTENDANCE);
        assertLocal(template, joined(AGENDA, ATTENDANCE), AGENDA, ATTENDANCE);
    }

    static Stream<List<CoachAskResponse>> unusableParts() {
        CoachAskResponse body = part("BODY_TREND", "LAST_3_MONTHS", "LOCAL", "체중 변화예요.");
        CoachAskResponse plateau = part("PLATEAU", "LAST_3_MONTHS", "LOCAL", "정체 여부예요.");
        return Stream.of(List.of(), List.of(AGENDA), List.of(AGENDA, AGENDA), List.of(AGENDA, ATTENDANCE, body, plateau),
            List.of(AGENDA, GUIDE), List.of(GUIDE, GUIDE),
            List.of(AGENDA, part("UNKNOWN", "TODAY", "CLARIFY", "다시 물어봐 주세요.")),
            List.of(AGENDA, part("ATTENDANCE", "TODAY", "CLARIFY", "다시 물어봐 주세요.")),
            List.of(AGENDA, part("ATTENDANCE", "NEXT_WEEK_MON", "LOCAL", "답")),
            List.of(AGENDA, part("LOW_ATTENDANCE", "NEXT_WEEK", "LOCAL", "답")),
            List.of(AGENDA, part("ATTENDANCE", "2026-12-29", "LOCAL", "답")),
            List.of(AGENDA, part("김회원", "TODAY", "LOCAL", "답")),
            List.of(AGENDA, part("ATTENDANCE", "TODAY", "LOCAL", " ")),
            List.of(guide("없는 안내", "/trainer/help#guide-unlisted")),
            List.of(guide("PT 일정 제안에 답하기", "/trainer/help#guide-me-pt")),
            List.of(guide("바뀐 제목", "/trainer/help#guide-pt-propose")),
            List.of(guide("식단 기록", "/diet")));
    }

    @ParameterizedTest
    @MethodSource("unusableParts")
    void partsThatAreNotApprovedSlotsNeverLeaveTheServer(List<CoachAskResponse> parts) {
        plan(AGENDA, ATTENDANCE);
        assertLocal("SUMMARY", joined(parts.toArray(CoachAskResponse[]::new)), parts.toArray(CoachAskResponse[]::new));
    }

    @Test
    void anAnswerMissingFromTheFallbackIsNeverPaidFor() {
        plan(AGENDA, ATTENDANCE);
        assertLocal("SUMMARY", joined(AGENDA), AGENDA, ATTENDANCE);
        assertLocal("SUMMARY", joined(ATTENDANCE, AGENDA), AGENDA, ATTENDANCE);
    }

    @Test
    void lostRightsBeforeTheCallSendNothing() {
        plan(AGENDA, ATTENDANCE);
        when(access.outsideOwnSandbox(TRAINER)).thenReturn(true);
        assertLocal("SUMMARY", joined(AGENDA, ATTENDANCE), AGENDA, ATTENDANCE);
        doThrow(new IllegalStateException("role")).when(access).requireTrainer(TRAINER);
        assertLocal("SUMMARY", joined(AGENDA, ATTENDANCE), AGENDA, ATTENDANCE);
    }

    @Test
    void withoutASettledFirstStageNothingIsSent() {
        incoming();
        CoachAskResponse fallback = joined(AGENDA, ATTENDANCE);
        assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), fallback)).isSameAs(fallback);
        assertThat(bodies).isEmpty();
        verify(gate, times(0)).reserveCall(any());

        plan(ATTENDANCE, AGENDA); // 모델이 고른 순서와 다르면 승인한 칸이 아니다.
        assertLocal("SUMMARY", fallback, AGENDA, ATTENDANCE);
    }

    // ---------------------------------------------------------------- 불렀지만 믿지 않는 경우

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "not json", "{}",
        "{\"version\":3,\"blocks\":[A,B],\"closing\":\"\"}",
        "{\"version\":\"4\",\"blocks\":[A,B],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,B]}",
        "{\"version\":4,\"blocks\":[A,B],\"closing\":null}",
        "{\"version\":4,\"blocks\":[A,B],\"closing\":\"회원이 좋아지고 있어요.\"}",
        "{\"version\":4,\"blocks\":[A,B],\"closing\":\"\",\"answer\":\"x\"}",
        "{\"version\":4,\"blocks\":[A,B],\"closing\":\"\",\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,B],\"closing\":\"\"} {}",
        "{\"version\":4,\"blocks\":[A],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[B,A],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,A],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,B,B],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1.0,\"heading\":\"출석 현황\"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":\"1\",\"heading\":\"출석 현황\"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":\"출석 현황\",\"value\":75}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":\"출석 현황 75%\"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":\"출석이 좋아진 회원\"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":\"체성분 추이\"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":\"출석 현황 \"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":\"\"}],\"closing\":\"\"}",
        "{\"version\":4,\"blocks\":[A,{\"slot\":1,\"heading\":null}],\"closing\":\"\"}"
    })
    void anyAnswerOutsideTheGrammarIsDroppedWholeAndNotRetried(String shape) {
        composed = shape.replace("A,", "{\"slot\":0,\"heading\":\"수업 일정\"},")
            .replace("A]", "{\"slot\":0,\"heading\":\"수업 일정\"}]")
            .replace("B,", "{\"slot\":1,\"heading\":\"출석 현황\"},").replace("B]", "{\"slot\":1,\"heading\":\"출석 현황\"}]");
        assertPaidButLocal();
    }

    @Test
    void anOversizedAnswerIsDropped() {
        composed = COMPOSED + " ".repeat(2000);
        assertPaidButLocal();
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 302, 400, 429, 500, 503})
    void anyOtherStatusIsDropped(int other) {
        plan(AGENDA, ATTENDANCE);
        status = other;
        assertDropped();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNUSED", "UNKNOWN", "settled", ""})
    void withoutAReceiptThatTheModelRanTheAnswerIsNotUsed(String other) {
        plan(AGENDA, ATTENDANCE);
        usage = other;
        assertDropped();
    }

    @Test
    void aReceiptForAnotherReservationIsNotUsed() {
        plan(AGENDA, ATTENDANCE);
        receiptId = reservations.getFirst();
        assertDropped();
    }

    @Test
    void aTimeoutIsNotRetried() {
        plan(AGENDA, ATTENDANCE);
        timesOut = true;
        assertDropped();
    }

    @Test
    void rightsThatChangedDuringTheCallDropTheComposition() {
        plan(AGENDA, ATTENDANCE);
        duringCall = () -> when(access.sameEpoch(TRAINER, 7L)).thenReturn(false);
        assertDropped();
    }

    // ---------------------------------------------------------------- 도구

    private void assertPaidButLocal() {
        plan(AGENDA, ATTENDANCE);
        assertDropped();
    }

    /** 한 번 보냈지만 쓰지 않았고, 다시 불러도 더 보내지 않는다. */
    private void assertDropped() {
        CoachAskResponse fallback = joined(AGENDA, ATTENDANCE);
        for (int i = 0; i < 2; i++) {
            assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), fallback)).isSameAs(fallback);
            assertThat(bodies).hasSize(2);
        }
        verify(gate, times(2)).reserveCall(any());
        verify(budget, times(2)).reserve(any(), any(), any());
    }

    private void assertLocal(String template, CoachAskResponse fallback, CoachAskResponse... parts) {
        assertThat(composition.render(template, List.of(parts), fallback)).isSameAs(fallback);
        assertThat(bodies).hasSize(1);
        verify(gate).reserveCall(any());
    }

    /** 새 요청에서 이 답들을 고른 v3 호출을 마친다. */
    private void plan(CoachAskResponse... chosen) {
        incoming();
        planned = Arrays.stream(chosen).map(each -> "{\"name\":\"" + each.topic() + "\",\"arguments\":{\"period\":\""
            + each.period() + "\"}}").collect(Collectors.joining(",", "{\"version\":3,\"toolCalls\":[",
            "],\"template\":\"SUMMARY\"}"));
        String body = client.post().uri("/coach-plan").contentType(MediaType.APPLICATION_JSON)
            .body("{\"version\":3,\"terms\":[\"일정\"],\"selected\":true,\"topic\":\"UNKNOWN\",\"period\":\"TODAY\",\"history\":[]}")
            .exchange((request, response) -> new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
        assertThat(body).isEqualTo(planned);
    }

    private ClientHttpResponse respond(MockClientHttpRequest request) throws IOException {
        String body = request.getBodyAsString(StandardCharsets.UTF_8);
        boolean second = body.contains("\"version\":4");
        String reservation = request.getHeaders().getFirst("X-Fitcore-Reservation-Id");
        bodies.add(body);
        reservations.add(reservation);
        if (second) {
            duringCall.run();
            if (timesOut) throw new SocketTimeoutException("read");
        }
        var response = new MockClientHttpResponse((second ? composed : planned).getBytes(StandardCharsets.UTF_8),
            second ? status : 200);
        response.getHeaders().set("X-Fitcore-Reservation-Id", second && receiptId != null ? receiptId : reservation);
        response.getHeaders().set("X-Fitcore-Usage", second ? usage : "SETTLED");
        response.getHeaders().set("X-Fitcore-Input-Tokens", "10");
        response.getHeaders().set("X-Fitcore-Output-Tokens", "20");
        return response;
    }

    private static void incoming() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    private static CoachAskResponse guide(String title, String path) {
        return part("GUIDE", "TODAY", "GUIDE", "안내예요.", new Source(title, path));
    }

    private static CoachAskResponse part(String topic, String period, String mode, String answer, Source... sources) {
        return new CoachAskResponse(answer, topic, period, mode, List.of(sources), List.of(new Row(topic, "값")),
            List.of("다음 질문"));
    }

    /** CoachAskService 가 여러 답을 잇는 방식과 같다. */
    private static CoachAskResponse joined(CoachAskResponse... parts) {
        List<CoachAskResponse> all = List.of(parts);
        return new CoachAskResponse(all.stream().map(CoachAskResponse::answer).collect(Collectors.joining("\n\n")),
            "ATTENDANCE", "THIS_MONTH", "AI", all.stream().flatMap(each -> each.sources().stream()).toList(),
            all.stream().flatMap(each -> each.rows().stream()).toList(), List.of("다음 질문"));
    }
}
