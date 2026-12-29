package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 한 질문의 여러 조회가 저마다의 기간과 대상으로 도구에 가는지 본다. 역할, 연결, 동의는 실제 빈과 필터 체인, H2 를 쓰고 도구와
 * 모델만 대역이다. 모두 합성 자료이며 네트워크를 쓰지 않는다.
 */
@SpringBootTest(properties = {"fit.trainer.enabled=true", "fit.trainer.help.enabled=true",
    "fit.trainer.help.semantic-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoachCompoundAskTest {
    private static final String CONSENTS = "/api/trainer/privacy/consents/";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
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
        when(roster.answer(any(), any(), any(), any())).thenAnswer(call -> facts(call.getArgument(2), call.getArgument(3)));
        when(health.answer(any(), any(), any(), any())).thenAnswer(call -> facts(call.getArgument(2), call.getArgument(3)));
        when(days.answer(any(), any(), any())).thenAnswer(call -> facts("DAY", call.getArgument(2)));
        when(ranking.answer(any(), any(), any())).thenAnswer(call -> facts(call.getArgument(1), call.getArgument(2)));
        trainer = trainer();
        member = member();
        link = connect(trainer, member);
    }

    private static CoachToolResult facts(String topic, String period) {
        return new CoachToolResult(topic + "/" + period, List.of(new Source("회원 관리", "/trainer/members")),
            List.of(new Row("합계", "3회")), List.of("그럼 지난달은?"));
    }

    private void planned(String tools) {
        when(planner.interpret(any(), anyBoolean(), any(), any())).thenReturn(Arrays.stream(tools.split(" "))
            .map(each -> each.split(":")).map(each -> new CoachIntentPlanner.Tool(Subject.of(each[0]),
                each.length == 1 ? null : When.of(each[1]))).toList());
    }

    @Test
    void threeAnswersKeepTheirOwnSubjectPeriodAndRows() throws Exception {
        planned("AGENDA:NEXT_WEEK_MON ATTENDANCE PT_BALANCE");
        JsonNode answer = body(ask("다음 주 월요일 일정이랑 지난달 출석률이랑 남은 횟수 알려줘", link, null), 200);

        assertThat(answer.path("answer").asText()).isEqualTo("[다음 주 월요일 선택한 회원 PT 일정] DAY/NEXT_WEEK_MON\n\n"
            + "[지난달 PT 출석] ATTENDANCE/LAST_MONTH\n\n[현재 남은 PT 횟수] PT_BALANCE/TODAY");
        assertThat(answer.path("rows").findValuesAsText("label")).containsExactly("다음 주 월요일 선택한 회원 PT 일정 · 합계",
            "지난달 PT 출석 · 합계", "현재 남은 PT 횟수 · 합계");
        assertThat(answer.path("sources")).hasSize(1);
        assertThat(answer.path("mode").asText()).isEqualTo("AI");
        assertThat(answer.path("topic").asText()).isEqualTo("PT_BALANCE");
        assertThat(answer.path("period").asText()).isEqualTo("TODAY");
        assertThat(answer.size()).isEqualTo(7);
        // 내보내기 전에 한 번 더 읽는다.
        verify(days, times(2)).answer(trainer, link, "NEXT_WEEK_MON");
        verify(roster, times(2)).answer(trainer, link, "ATTENDANCE", "LAST_MONTH");
        verify(roster, times(2)).answer(trainer, link, "PT_BALANCE", "TODAY");
        verifyNoMoreInteractions(days, roster);
        verifyNoInteractions(health, ranking);
    }

    /** 모델이 순서를 바꿔도 질문의 순서로 답하고, 마지막에 물은 것이 다음 질문의 문맥이다. */
    @Test
    void theQuestionDecidesTheOrder() throws Exception {
        planned("BENCH_TREND:LAST_MONTH ATTENDANCE:THIS_MONTH");
        JsonNode answer = body(ask("이번달출석률이랑지난달벤치추이", link, null), 200);
        assertThat(answer.path("answer").asText()).startsWith("[이번 달 PT 출석] ").contains("[지난달 벤치프레스 추이] ");
        assertThat(answer.path("topic").asText()).isEqualTo("BENCH_TREND");
        assertThat(answer.path("period").asText()).isEqualTo("LAST_MONTH");
    }

    /** 한 절에서 전체를 물었다고 다른 절의 회원 한 명을 전체로 넓히거나, 전체 조회에 고른 회원을 넘기지 않는다. */
    @Test
    void eachClauseKeepsItsOwnAudience() throws Exception {
        planned("PT_UNSCHEDULED:NEXT_WEEK AGENDA:THIS_WEEK");
        JsonNode mixed = body(ask("다음 주 PT 안 잡힌 회원 알려줘. 이번 주 일정도 알려줘", link, null), 200);
        assertThat(mixed.path("answer").asText()).contains("[다음 주 PT 안 잡힌 회원]", "[이번 주 선택한 회원 PT 일정]");
        verify(roster, times(2)).answer(trainer, null, "PT_UNSCHEDULED", "NEXT_WEEK");
        verify(roster, times(2)).answer(trainer, link, "AGENDA", "THIS_WEEK");
        verifyNoMoreInteractions(roster);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 달 출석률이랑 다음 주 일정      | ATTENDANCE:LAST_MONTH AGENDA:NEXT_WEEK
        이번 달 출석률이랑 지난달 운동한 날   | ATTENDANCE:LAST_MONTH WORKOUT_DATES:THIS_MONTH
        이번 달 출석률이랑 다음 주 일정      | ATTENDANCE:THIS_MONTH
        이번 달 출석률이랑 다음 주 일정      | ATTENDANCE:THIS_MONTH BODY_TREND:THIS_MONTH
        이번 달 출석률이랑 다음 주 일정      | ATTENDANCE:THIS_MONTH INACTIVE
        지난주 출석률이랑 이번 주 일정       | ATTENDANCE:THIS_MONTH AGENDA:THIS_WEEK
        전체 회원 출석률이랑 체중 변화       | ATTENDANCE BODY_TREND
        """)
    void aMismatchReadsNothing(String question, String tools) throws Exception {
        planned(tools);
        JsonNode answer = body(ask(question, link, null), 200);
        assertThat(answer.path("mode").asText()).isEqualTo("CLARIFY");
        assertThat(answer.path("topic").asText()).isEqualTo("UNKNOWN");
        assertThat(answer.path("rows")).isEmpty();
        verifyNoInteractions(roster, health, days, ranking);
    }

    @Test
    void anUnreadablePartIsNamedInsteadOfDropped() throws Exception {
        when(roster.answer(any(), any(), any(), any())).thenAnswer(call -> {
            if ("PT_BALANCE".equals(call.getArgument(2))) throw new IllegalStateException("private");
            return facts(call.getArgument(2), call.getArgument(3));
        });
        planned("PT_BALANCE ATTENDANCE:THIS_MONTH");
        String answer = body(ask("남은 횟수랑 이번 달 출석률", link, null), 200).path("answer").asText();
        assertThat(answer).startsWith("[현재 남은 PT 횟수] 지금은 기록을 확인할 수 없어").endsWith("ATTENDANCE/THIS_MONTH");
    }

    /** 앞의 답을 만든 뒤 동의를 거두면 이미 만든 답도 내보내지 않는다. */
    @Test
    void consentWithdrawnBetweenPartsRefusesTheWholeAnswer() throws Exception {
        when(health.answer(any(), any(), any(), any())).thenAnswer(call -> {
            try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
                pool.submit(() -> body(call(member, delete(CONSENTS + "SENSITIVE")), 200)).get(10, TimeUnit.SECONDS);
            }
            return facts(call.getArgument(2), call.getArgument(3));
        });
        planned("ATTENDANCE:THIS_MONTH BODY_TREND:LAST_MONTH");
        MockHttpServletResponse refused = ask("이번 달 출석률이랑 지난달 체중 변화", link, null);
        assertThat(refused.getStatus()).isEqualTo(404);
        assertThat(text(refused)).doesNotContain("ATTENDANCE/", "BODY_TREND/");
    }

    @Test
    void aFollowUpWithTwoPeriodsAsksTheSameSubject() throws Exception {
        planned("ATTENDANCE:THIS_MONTH ATTENDANCE:LAST_MONTH");
        JsonNode answer = body(ask("그럼 이번 달이랑 지난달은?", link, Map.of("topic", "ATTENDANCE", "period", "LAST_3_MONTHS")), 200);
        assertThat(answer.path("answer").asText())
            .isEqualTo("[이번 달 PT 출석] ATTENDANCE/THIS_MONTH\n\n[지난달 PT 출석] ATTENDANCE/LAST_MONTH");
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = ? WHERE user_id = ?", role, "합성", userId);
        return userId;
    }

    private String trainer() {
        String userId = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        return userId;
    }

    private String member() throws Exception {
        String userId = user("MEMBER");
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            body(call(userId, put(CONSENTS + purpose).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version()))), 200);
        }
        return userId;
    }

    private String connect(String trainerId, String memberId) throws Exception {
        String code = body(call(trainerId, post("/api/trainer/members/code")), 200).path("code").asText();
        String applicationId = body(call(memberId, post("/api/trainer/members/applications")
            .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"%s\"}".formatted(code))), 200)
            .path("applicationId").asText();
        return body(call(trainerId, post("/api/trainer/members/{id}/approve", applicationId)), 200)
            .path("linkId").asText();
    }

    private MockHttpServletResponse ask(String question, String linkId, Map<String, String> context) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("question", question);
        request.put("linkId", linkId);
        request.put("context", context);
        return call(trainer, post("/api/trainer/help/ask").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(request)));
    }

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
