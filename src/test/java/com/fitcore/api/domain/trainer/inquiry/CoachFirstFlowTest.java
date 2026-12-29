package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 질문이 실제로 모델까지 가는지 본다. 컨트롤러, 서비스, 계획기, 유료 인터셉터, 원장은 모두 실제이고 네트워크 전송과 조회 도구만
 * 가짜다. 질문은 모두 이 테스트를 위해 지은 것이며 외부 자료에서 가져오지 않았다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-internal-token-0123456789", "ai.server.url=http://offline.invalid",
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.help.planner-enabled=true",
    "fit.trainer.help.semantic-enabled=true","fit.trainer.help.first-enabled=true",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=1000", "fit.trainer.cost.enabled=true",
    "fit.trainer.cost.mode=PREPAID", "fit.trainer.cost.prepaid.available-usd=0.05",
    "fit.trainer.cost.evidence.prepaid-approved=true", "fit.trainer.cost.evidence.autoreload-disabled=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.features.workout.model=synthetic",
    "fit.trainer.cost.features.workout.input-usd-per-million=1",
    "fit.trainer.cost.features.workout.output-usd-per-million=2"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class CoachFirstFlowTest {
    private static final CoachToolResult FACTS =
        new CoachToolResult("확인한 답이에요.", List.of(new Source("회원 관리", "/trainer/members")), List.of(), List.of());

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private AiBudgetService budget;
    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;
    @MockitoBean
    private CoachRosterTools roster;
    @MockitoBean
    private CoachHealthTools health;
    @MockitoBean
    private CoachHelpTools help;
    @MockitoBean
    private CoachRankingTools ranking;
    @MockitoBean
    private CoachDayTools days;

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> plans = new ArrayList<>();
    private String chosen = "";
    private int status = 200;
    private boolean ready = true;
    private String trainer;
    private String link;

    @BeforeEach
    void setUp() throws Exception {
        ReflectionTestUtils.setField(budget, "clock", Clock.fixed(Instant.parse("2026-12-30T00:00:00Z"), ZoneOffset.UTC));
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call -> {
            HttpMethod method = call.getArgument(1);
            return new MockClientHttpRequest(method, call.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    if (method == HttpMethod.GET) {
                        var probe = response("{\"paidReady\":" + ready + ",\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1}", 200);
                        probe.getHeaders().set("X-Fitcore-Coach-Plan-V2", "1");
                        probe.getHeaders().set("X-Fitcore-Coach-Plan-V3", "1"); return probe;
                    }
                    plans.add(getBodyAsString());
                    var response = response(mockPlan(getBodyAsString()), status);
                    response.getHeaders().set("X-Fitcore-Reservation-Id", getHeaders().getFirst("X-Fitcore-Reservation-Id"));
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "200");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "10");
                    return response;
                }
            };
        });
        when(roster.answer(any(), any(), any(), any())).thenReturn(FACTS);
        when(health.answer(any(), any(), any(), any())).thenReturn(FACTS);
        when(ranking.answer(any(), any(), any())).thenReturn(FACTS);
        when(days.answer(any(), any(), any())).thenReturn(FACTS);
        when(help.answer(any())).thenReturn(FACTS);
        trainer = user("TRAINER");
        CreditFixture.fund(jdbc, trainer, 1000);
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        String member = user("MEMBER");
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            body(member, put("/api/trainer/privacy/consents/" + purpose),
                Map.of("version", purpose.version(), "confirmed", true));
        }
        String code = body(trainer, post("/api/trainer/members/code"), Map.of()).path("code").asText();
        String application = body(member, post("/api/trainer/members/applications"), Map.of("code", code))
            .path("applicationId").asText();
        link = body(trainer, post("/api/trainer/members/{id}/approve", application), Map.of()).path("linkId").asText();
        cleanLedger();
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        cleanLedger();
    }


    private String template = "DIRECT";

    private String mockPlan(String input) throws IOException {
        if (json.readTree(input).path("version").asInt() == 4) {
            String blocks = template.equals("STEPS")
                ? "[{\"slot\":0,\"heading\":\"이용 방법\"}]"
                : "[{\"slot\":0,\"heading\":\"출석 현황\"},{\"slot\":1,\"heading\":\"수업 일정\"}]";
            return "{\"version\":4,\"blocks\":" + blocks + ",\"closing\":\"\"}";
        }
        return "{\"version\":3,\"toolCalls\":[" + chosen + "],\"template\":\"" + template + "\"}";
    }

    private void fixture(String key, JsonNode value) throws Exception {
        String folder = System.getenv("FC_SYNTHETIC_FIXTURES");
        if (folder != null) java.nio.file.Files.writeString(java.nio.file.Path.of(folder, key + ".json"), value.toString());
    }

    @Test
    void compoundUsesTwoIndependentRequestsAndOnlySlotNames() throws Exception {
        plan("ATTENDANCE", "THIS_MONTH");
        String first = chosen;
        plan("AGENDA", "NEXT_WEEK");
        chosen = first + "," + chosen;
        template = "SUMMARY";
        var value = ask("이번 달 출석률이랑 다음 주 일정", null);
        assertThat(plans).hasSize(2);
        assertThat(plans.getLast()).doesNotContain(link, trainer, "확인한 답", "회원 관리", "출석률");
        assertThat(value.path("answer").asText()).contains("출석 현황", "수업 일정", "확인한 답");
        assertThat(value.path("parts").size()).isEqualTo(2);
        assertThat(value.path("period").asText()).isEqualTo("NEXT_WEEK");
        fixture("compound", value);
    }

    @Test
    void groundedGuideUsesOnlyAnApprovedSlug() throws Exception {
        plan("GUIDE", "DEFAULT");
        template = "STEPS";
        when(help.answer(any())).thenReturn(new CoachToolResult("초대 코드 만들기",
            List.of(new Source("참여 코드로 회원 초대하기", "/trainer/help#guide-member-code")), List.of(), List.of()));
        var value = ask("회원 초대하는 방법 알려줘", null);
        assertThat(plans).hasSize(2);
        assertThat(plans.getLast()).contains("member-code").doesNotContain("초대", "/trainer", link);
        assertThat(value.path("answer").asText()).contains("이용 방법", "초대 코드 만들기");
        fixture("guide", value);
    }

    @Test
    void oneLookupIsOneCall() throws Exception {
        plan("ATTENDANCE", "THIS_MONTH");
        var value = ask("이번 달 출석 어땠어요?", null);
        assertThat(value.path("mode").asText()).isEqualTo("AI");
        assertThat(plans).hasSize(1);
        fixture("single", value);
    }

    @Test
    void crossPersonAndActionAreBlockedBeforeAnyReservation() throws Exception {
        for (String input : List.of("선택된 사람 말고 다른 사람의 PT 알려줄래?", "PT 일정 보고 다음 주 약속 취소까지 부탁해")) {
            var value = ask(input, null);
            assertThat(value.path("mode").asText()).isEqualTo("CLARIFY");
            fixture("clarify", value);
        }
        assertThat(plans).isEmpty();
    }
    private void plan(String tool, String period) {
        chosen = "{\"name\":\"%s\",\"arguments\":{\"period\":\"%s\"}}".formatted(tool, period);
    }

    private JsonNode ask(String question, Map<String, String> context) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("question", question);
        request.put("linkId", link);
        request.put("context", context);
        return body(trainer, post("/api/trainer/help/ask"), request);
    }

    private JsonNode body(String userId, MockHttpServletRequestBuilder request, Object content) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        var response = mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(content))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }

    private void cleanLedger() {
        jdbc.update("DELETE FROM ai_budget_reservations");
        jdbc.update("DELETE FROM ai_request_limits");
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test")
            .status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    private static MockClientHttpResponse response(String body, int status) {
        return new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
    }
}
