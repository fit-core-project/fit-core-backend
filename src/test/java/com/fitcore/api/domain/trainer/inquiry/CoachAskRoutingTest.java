package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 회원 비교와 하루 일정이 맞는 도구에 맞는 범위로 가는지 본다. 역할, 연결, 동의는 실제 빈과 필터 체인, H2 를 쓰고 도구와 모델만
 * 대역이다. 모두 합성 자료이며 네트워크를 쓰지 않는다.
 */
@SpringBootTest(properties = {"fit.trainer.enabled=true", "fit.trainer.help.enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class CoachAskRoutingTest {
    private static final String ASK = "/api/trainer/help/ask";
    private static final String CONSENTS = "/api/trainer/privacy/consents/";
    private static final String LOWEST = "이번달 출석률 가장 낮은 회원";
    private static final String PLATEAU = "최근 중량이 정체된 회원 찾아줘";
    private static final String MONDAY = "다음주 월요일 PT 일정 알려줘";
    private static final CoachToolResult FACTS = new CoachToolResult("확인한 답이에요.",
        List.of(new Source("회원 관리", "/trainer/members")), List.of(new Row("합계", "3회")), List.of("그럼 지난달은?"));

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private CoachAskService service;
    @MockitoBean
    private CoachRankingTools ranking;
    @MockitoBean
    private CoachDayTools days;
    @MockitoBean
    private CoachRosterTools roster;
    @MockitoBean
    private CoachHealthTools health;
    @MockitoBean
    private CoachHelpTools help;
    @MockitoBean
    private CoachIntentPlanner planner;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;

    @BeforeEach
    void setUp() throws Exception {
        when(ranking.answer(any(), any(), any())).thenReturn(FACTS);
        when(days.answer(any(), any(), any())).thenReturn(FACTS);
        when(roster.answer(any(), any(), any(), any())).thenReturn(FACTS);
        when(help.answer(any())).thenReturn(new CoachToolResult("안내가 없어요.", List.of(), List.of(), List.of()));
        trainer = trainer();
        member = member("김하나");
        link = connect(trainer, member);
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 도구와 범위

    /** 회원을 골라 두었어도 전체를 비교하고, 고른 회원 기준이라고 말하지 않는다. */
    @ParameterizedTest
    @CsvSource({LOWEST + ",LOW_ATTENDANCE,THIS_MONTH", "지난달 출석률 제일 낮은 회원 누구야,LOW_ATTENDANCE,LAST_MONTH",
        PLATEAU + ",ROSTER_PLATEAU,LAST_3_MONTHS", "이번 달 중량 정체된 회원,ROSTER_PLATEAU,THIS_MONTH"})
    void aComparisonGoesToTheRankingTool(String question, String topic, String period) throws Exception {
        for (String selected : new String[] {link, null}) {
            clearInvocations(ranking);
            assertThat(body(ask(trainer, question, selected), 200)).isEqualTo(json.readTree("""
                {"answer":"확인한 답이에요.","topic":"%s","period":"%s","mode":"LOCAL",
                 "sources":[{"title":"회원 관리","path":"/trainer/members"}],
                 "rows":[{"label":"합계","value":"3회"}],"suggestions":["그럼 지난달은?"]}
                """.formatted(topic, period)));
            verify(ranking).answer(trainer, topic, period);
            verifyNoMoreInteractions(ranking);
        }
        verifyNoInteractions(planner, days, roster, health, help);
    }

    @Test
    void aDayGoesToTheDayToolForTheRightPerson() throws Exception {
        JsonNode answer = body(ask(trainer, MONDAY, link), 200);
        assertThat(answer.path("topic").asText()).isEqualTo("AGENDA");
        assertThat(answer.path("period").asText()).isEqualTo("NEXT_WEEK_MON");
        assertThat(answer.path("mode").asText()).isEqualTo("LOCAL");
        verify(days).answer(trainer, link, "NEXT_WEEK_MON");

        body(ask(trainer, MONDAY, null), 200);
        verify(days).answer(trainer, null, "NEXT_WEEK_MON");
        // 고른 회원이 있어도 "내 일정"과 "누구"는 트레이너의 전체 일정이다.
        body(ask(trainer, "이번 주 금요일 내 일정 알려줘", link), 200);
        verify(days).answer(trainer, null, "THIS_WEEK_FRI");
        body(ask(trainer, "이번 주 일요일에 누구 수업 있어?", link), 200);
        verify(days).answer(trainer, null, "THIS_WEEK_SUN");

        assertThat(body(ask(trainer, "박두리 회원 다음 주 화요일 PT 일정", link), 200).path("answer").asText())
            .isEqualTo("지금 선택한 회원 기준이에요. 확인한 답이에요.");
        verify(days).answer(trainer, link, "NEXT_WEEK_TUE");
        assertClarified(body(ask(trainer, "박두리 회원 다음 주 화요일 PT 일정", null), 200), "회원을 한 명 먼저 선택");

        verifyNoMoreInteractions(days);
        verifyNoInteractions(planner, ranking, roster, health, help);
    }

    @Test
    void aWholeWeekStillGoesToTheRosterTool() throws Exception {
        body(ask(trainer, "다음 주 PT 일정 알려줘", link), 200);
        verify(roster).answer(trainer, link, "AGENDA", "NEXT_WEEK");
        verifyNoInteractions(days, ranking, planner);
    }

    /** 답할 수 없는 질문은 가까운 답으로 바꾸지 않고, 모델에도 보내지 않는다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        다음 주 출석률 가장 낮은 회원          | 아직 오지 않은
        다음 주 중량 정체된 회원              | 아직 오지 않은
        지난주 출석률 가장 낮은 회원           | 가운데 하나로
        이번 주 월요일 출석률 가장 낮은 회원     | 가운데 하나로
        출석률 가장 높은 회원                | 회원끼리 비교
        김하나 출석률 가장 낮은 회원이야?       | 회원끼리 비교
        이 회원 중량이 정체된 회원이야?         | 회원끼리 비교
        벤치 정체된 회원 찾아줘               | 회원끼리 비교
        월요일 PT 일정 알려줘                | 가운데 하나로
        다음 주 월요일이랑 화요일 PT 일정       | 가운데 하나로
        다음 주 월요일 PT 일정이랑 출석 알려줘    | 가운데 하나로
        다음 주 월요일 PT 어때?              | 가운데 하나로
        이번 주 월요일 출석 알려줘             | 가운데 하나로
        다음 주 월요일 PT 안 잡힌 회원 알려줘     | 가운데 하나로
        다음 주 월요일 PT 예약해줘            | 조회만
        """)
    void anUnsupportedQuestionReachesNoTool(String question, String reason) throws Exception {
        for (String selected : new String[] {link, null}) {
            JsonNode answer = body(ask(trainer, question, selected), 200);
            assertClarified(answer, reason);
            assertThat(answer.toString()).doesNotContain("김하나");
        }
        verifyNoInteractions(planner, ranking, days, roster, health, help);
    }

    // ---------------------------------------------------------------- 이어 묻기

    @Test
    void theAnswerIsUsableAsTheNextContext() throws Exception {
        JsonNode today = body(ask(trainer, "오늘 일정 알려줘", link), 200);
        JsonNode monday = body(ask(trainer, "다음주 월요일", link, context(today)), 200);
        verify(days).answer(trainer, link, "NEXT_WEEK_MON");
        JsonNode tuesday = body(ask(trainer, "그럼 화요일은?", link, context(monday)), 200);
        verify(days).answer(trainer, link, "NEXT_WEEK_TUE");
        body(ask(trainer, "그럼 다음 주는?", link, context(tuesday)), 200);
        verify(roster).answer(trainer, link, "AGENDA", "NEXT_WEEK");
        // 고른 회원은 이어지지 않는다. 고르지 않았으면 전체 일정이다.
        body(ask(trainer, "그럼 수요일은?", null, context(tuesday)), 200);
        verify(days).answer(trainer, null, "NEXT_WEEK_WED");

        JsonNode lowest = body(ask(trainer, LOWEST, link), 200);
        body(ask(trainer, "그럼 지난달은?", link, context(lowest)), 200);
        verify(ranking).answer(trainer, "LOW_ATTENDANCE", "LAST_MONTH");
        verifyNoInteractions(planner, health, help);
    }

    @Test
    void theDayOrTheComparisonIsNotCarriedIntoAnotherQuestion() throws Exception {
        Map<String, String> monday = Map.of("topic", "AGENDA", "period", "NEXT_WEEK_MON");
        body(ask(trainer, "출석은?", link, monday), 200);
        verify(roster).answer(trainer, link, "ATTENDANCE", "THIS_MONTH");
        body(ask(trainer, "출석률 가장 낮은 회원은?", link, monday), 200);
        verify(ranking).answer(trainer, "LOW_ATTENDANCE", "THIS_MONTH");
        assertClarified(body(ask(trainer, "지난달 매출은?", link, monday), 200), "알지 못했어요");
        assertClarified(body(ask(trainer, "다음주 월요일", link), 200), "알지 못했어요");
        assertClarified(body(ask(trainer, "월요일은?", link, Map.of("topic", "AGENDA", "period", "TODAY")), 200),
            "가운데 하나로");
        assertClarified(body(ask(trainer, "다음주 월요일", link, Map.of("topic", "LOW_ATTENDANCE", "period", "THIS_MONTH")),
            200), "가운데 하나로");
        assertClarified(body(ask(trainer, "그럼 이 회원은?", link, Map.of("topic", "LOW_ATTENDANCE", "period", "THIS_MONTH")),
            200), "회원끼리 비교");
        verifyNoMoreInteractions(ranking);
        verifyNoInteractions(days, planner, health);
    }

    /** 아는 이름이어도 우리가 답한 적이 없는 짝이면 거절하고, 받은 값은 되풀이하지 않는다. */
    @ParameterizedTest
    @CsvSource({"ATTENDANCE,NEXT_WEEK_MON", "WORKOUT_DATES,THIS_WEEK_MON", "PT_UNSCHEDULED,NEXT_WEEK_MON",
        "UNKNOWN,NEXT_WEEK_MON", "GUIDE,THIS_WEEK_SUN", "LOW_ATTENDANCE,NEXT_WEEK", "ROSTER_PLATEAU,NEXT_WEEK",
        "LOW_ATTENDANCE,THIS_WEEK_MON", "ROSTER_PLATEAU,NEXT_WEEK_SUN", "AGENDA,LAST_WEEK_MON", "AGENDA,NEXT_WEEK_MONDAY",
        "AGENDA,next_week_mon", "low_attendance,THIS_MONTH", "SECRET,NEXT_WEEK_MON", "LOW_ATTENDANCE,SECRET",
        "NEXT_WEEK_MON,AGENDA", "AGENDA,", ",NEXT_WEEK_MON"})
    void anInvalidContextIsRejectedWithoutEchoingIt(String topic, String period) throws Exception {
        Map<String, String> context = new HashMap<>();
        context.put("topic", topic);
        context.put("period", period);
        for (String question : List.of("다음주 월요일", LOWEST, "오늘 일정 알려줘")) {
            assertDenied(ask(trainer, question, link, context), 400);
        }
        verifyNoInteractions(planner, ranking, days, roster, health, help);
    }

    // ---------------------------------------------------------------- 권한

    @ParameterizedTest
    @ValueSource(strings = {LOWEST, PLATEAU, MONDAY})
    void onlyAnActiveTrainerWithAUsableLinkMayAsk(String question) throws Exception {
        assertThat(mockMvc.perform(post(ASK).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("question", question)))).andReturn().getResponse().getStatus()).isEqualTo(401);
        assertDenied(ask(member, question, null), 403);
        assertDenied(ask(user("ADMIN", "관리자"), question, link), 403);

        String otherLink = connect(trainer(), member("박두리"));
        String ended = connect(trainer, member("이세나"));
        jdbc.update("UPDATE trainer_links SET revoked_at = CURRENT_TIMESTAMP, active_marker = NULL WHERE link_id = ?", ended);
        for (String refused : List.of(otherLink, ended, UUID.randomUUID().toString(), link.toUpperCase(), "", "' OR 1=1 --")) {
            assertDenied(ask(trainer, question, refused), 404);
        }

        assertRefused(() -> service.ask(JwtFilter.DEMO_USER_ID, new CoachAskRequest(question, null, null)));
        SandboxPrincipal sandbox = new SandboxPrincipal(users.findById(trainer).orElseThrow(), UUID.randomUUID().toString());
        SecurityContextHolder.getContext()
            .setAuthentication(new UsernamePasswordAuthenticationToken(sandbox, null, List.of()));
        assertRefused(() -> service.ask(trainer, new CoachAskRequest(question, null, null)));

        body(call(member, delete(CONSENTS + "SERVICE")), 200);
        assertDenied(ask(trainer, question, link), 404);
        verifyNoInteractions(planner, ranking, days, roster, health, help);
    }

    /** 도구가 읽는 사이 끝난 역할이나 연결의 답은 내보내지 않는다. 강등됐다가 바로 돌아와도 같다. */
    @ParameterizedTest
    @CsvSource({"DISCONNECTED,404", "TRAINER_RESTORED,404", "TRAINER_DEMOTED,403"})
    void accessLostWhileTheToolReadsRefusesTheLateAnswer(String change, int status) throws Exception {
        when(ranking.answer(any(), any(), any())).thenAnswer(call -> loseAccess(change));
        assertDenied(ask(trainer, LOWEST, link), status);

        String anotherTrainer = trainer();
        trainer = anotherTrainer;
        member = member("박두리");
        link = connect(trainer, member);
        when(days.answer(any(), any(), any())).thenAnswer(call -> loseAccess(change));
        assertDenied(ask(trainer, MONDAY, link), status);
    }

    // ---------------------------------------------------------------- 도구의 답

    @ParameterizedTest
    @ValueSource(strings = {LOWEST, MONDAY})
    void aRefusalFailureOrIdentifierNeverLeavesTheServer(String question, CapturedOutput output) throws Exception {
        answerBoth(new BusinessException(ErrorCode.ACCESS_DENIED));
        assertDenied(ask(trainer, question, link), 404);
        answerBoth(new IllegalStateException("SECRET " + member));
        assertUnavailable(body(ask(trainer, question, link), 200));
        for (CoachToolResult unusable : new CoachToolResult[] {null,
            new CoachToolResult("답 " + member, List.of(), List.of(), List.of()),
            new CoachToolResult("답", List.of(), List.of(new Row(link, "3회")), List.of())}) {
            reset(ranking, days);
            when(ranking.answer(any(), any(), any())).thenReturn(unusable);
            when(days.answer(any(), any(), any())).thenReturn(unusable);
            assertUnavailable(body(ask(trainer, question, link), 200));
        }
        assertThat(output).contains("event=coach_tool_failed").doesNotContain("SECRET", member, link, question);
    }

    /** 도구가 아직 없으면 다른 도구나 모델로 대신하지 않고, 권한은 그대로 확인한다. */
    @Test
    void withoutTheNewToolsTheServiceStartsAndAnswersNothing() {
        TrainerAccess access = mock(TrainerAccess.class);
        new ApplicationContextRunner().withUserConfiguration(CoachAskService.class)
            .withPropertyValues("fit.trainer.enabled=true", "fit.trainer.help.enabled=true")
            .withBean(TrainerAccess.class, () -> access)
            .withBean(TrainerLinks.class, () -> mock(TrainerLinks.class))
            .withBean(TrainerConsent.class, () -> mock(TrainerConsent.class))
            .withBean(CoachRosterTools.class, () -> roster).withBean(CoachHealthTools.class, () -> health)
            .withBean(CoachHelpTools.class, () -> help).withBean(CoachIntentPlanner.class, () -> planner)
            .run(context -> {
                assertThat(context).hasNotFailed();
                CoachAskService alone = context.getBean(CoachAskService.class);
                for (String question : List.of(LOWEST, PLATEAU, MONDAY)) {
                    CoachAskResponse answer = alone.ask("trainer", new CoachAskRequest(question, null, null));
                    assertThat(answer.answer()).contains("확인할 수 없어");
                    assertThat(answer.rows()).isEmpty();
                    assertThat(answer.sources()).isEmpty();
                }
                when(access.outsideOwnSandbox("trainer")).thenReturn(true);
                assertRefused(() -> alone.ask("trainer", new CoachAskRequest(LOWEST, null, null)));
            });
        verifyNoInteractions(planner, roster, health, help);
    }

    // ---------------------------------------------------------------- 확인

    private static void assertClarified(JsonNode answer, String reason) {
        assertThat(answer.path("mode").asText()).isEqualTo("CLARIFY");
        assertThat(answer.path("topic").asText()).isEqualTo("UNKNOWN");
        assertThat(answer.path("answer").asText()).contains(reason);
        assertThat(answer.path("rows")).isEmpty();
        assertThat(answer.path("suggestions")).isNotEmpty();
    }

    private static void assertUnavailable(JsonNode answer) {
        assertThat(answer.path("answer").asText()).contains("확인할 수 없어");
        assertThat(answer.path("sources")).isEmpty();
        assertThat(answer.path("rows")).isEmpty();
    }

    private static void assertDenied(MockHttpServletResponse response, int status) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(text(response)).doesNotContain("SECRET", "NEXT_WEEK", "ATTENDANCE", "김하나", "확인한 답이에요", "suggestions");
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
    }

    private static void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
    }

    private void answerBoth(RuntimeException failure) {
        reset(ranking, days);
        when(ranking.answer(any(), any(), any())).thenThrow(failure);
        when(days.answer(any(), any(), any())).thenThrow(failure);
    }

    private static Map<String, String> context(JsonNode answer) {
        return Map.of("topic", answer.path("topic").asText(), "period", answer.path("period").asText());
    }

    /** 다른 요청이 먼저 커밋한 것처럼 별도 스레드에서 끝까지 실행한다. */
    private CoachToolResult loseAccess(String change) throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            return pool.submit(() -> {
                switch (change) {
                    case "DISCONNECTED" ->
                        assertThat(call(member, delete("/api/trainer/links/{id}", link)).getStatus()).isEqualTo(204);
                    case "TRAINER_RESTORED" -> account(trainer, "TRAINER");
                    default -> account(trainer, "MEMBER");
                }
                return FACTS;
            }).get(10, TimeUnit.SECONDS);
        }
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = ? WHERE user_id = ?", role, nickname, userId);
        return userId;
    }

    private String trainer() {
        String userId = user("TRAINER", "코치");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        return userId;
    }

    private String member(String nickname) throws Exception {
        String userId = user("MEMBER", nickname);
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            body(call(userId, put(CONSENTS + purpose).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version()))), 200);
        }
        return userId;
    }

    /** 강등과 복구는 모두 epoch 를 올린다. */
    private void account(String userId, String role) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?", role,
            userId);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainerId, String memberId) throws Exception {
        String code = body(call(trainerId, post("/api/trainer/members/code")), 200).path("code").asText();
        String applicationId = body(call(memberId, post("/api/trainer/members/applications")
            .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"%s\"}".formatted(code))), 200)
            .path("applicationId").asText();
        return body(call(trainerId, post("/api/trainer/members/{id}/approve", applicationId)), 200)
            .path("linkId").asText();
    }

    // ---------------------------------------------------------------- 요청

    private MockHttpServletResponse ask(String userId, String question, String linkId) throws Exception {
        return ask(userId, question, linkId, null);
    }

    private MockHttpServletResponse ask(String userId, String question, String linkId, Map<String, String> context)
        throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("question", question);
        request.put("linkId", linkId);
        request.put("context", context);
        return call(userId, post(ASK).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(request)));
    }

    /** 매번 새 토큰을 쓴다. 옛 토큰이 막힌 것을 연결이 막힌 것으로 착각하지 않기 위해서다. */
    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
