package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 권한, 준비 확인, 횟수, 선불 원장은 실제이고 네트워크 전송만 가짜다. 한 번의 최대 비용은 35,840 마이크로달러, 승인 금액은 50,000
 * 이라 첫 호출이 정산되어야 둘째 예약이 들어간다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-internal-token-0123456789", "ai.server.url=http://offline.invalid",
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.help.planner-enabled=true",
    "fit.trainer.help.semantic-enabled=true",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=2", "fit.trainer.cost.enabled=true",
    "fit.trainer.cost.mode=PREPAID", "fit.trainer.cost.prepaid.available-usd=0.05",
    "fit.trainer.cost.evidence.prepaid-approved=true", "fit.trainer.cost.evidence.autoreload-disabled=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.features.workout.model=synthetic",
    "fit.trainer.cost.features.workout.input-usd-per-million=1",
    "fit.trainer.cost.features.workout.output-usd-per-million=2"
})
@ActiveProfiles("test")
class CoachCompositionBudgetTest {
    private static final CoachAskResponse AGENDA = part("AGENDA", "THIS_WEEK", "확정 일정은 3건이에요.");
    private static final CoachAskResponse ATTENDANCE = part("ATTENDANCE", "THIS_MONTH", "출석률은 75%예요.");
    private static final CoachAskResponse FALLBACK =
        part("ATTENDANCE", "THIS_MONTH", AGENDA.answer() + "\n\n" + ATTENDANCE.answer());

    @Autowired
    private CoachComposition composition;
    @Autowired
    private RestClient aiRestClient;
    @Autowired
    private AiBudgetService budget;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;

    private final List<String> sent = new ArrayList<>();
    private String outputTokens = "10";
    private UserProfileEntity trainer;

    @BeforeEach
    void setUp() throws Exception {
        ReflectionTestUtils.setField(budget, "clock",
            Clock.fixed(Instant.parse("2026-12-30T00:00:00Z"), ZoneOffset.UTC));
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call ->
            new MockClientHttpRequest(call.getArgument(1, HttpMethod.class), call.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    return respond(this);
                }
            });
        trainer = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?", trainer.getUserId());
        CreditFixture.fund(jdbc, trainer.getUserId(), 10);
        var principal = new PrincipalDetails(trainer);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM ai_budget_reservations");
        jdbc.update("DELETE FROM ai_request_limits");
    }

    @Test
    void theTwoStagesAreTwoCountedReservationsAfterOneProbe() {
        plan();
        CoachAskResponse result = composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), FALLBACK);

        assertThat(result.answer()).isEqualTo("수업 일정\n확정 일정은 3건이에요.\n\n출석 현황\n출석률은 75%예요.");
        assertThat(sent).hasSize(3);
        assertThat(sent.getFirst()).startsWith("GET http://offline.invalid/internal/ai/paid-readiness");
        assertThat(sent.getLast()).startsWith("POST http://offline.invalid/api/ai/coach-plan {\"version\":4,")
            .doesNotContain(trainer.getUserId(), "75", "출석");
        assertThat(jdbc.queryForList("SELECT CONCAT(feature, ' ', status, ' ', charged_micro) FROM ai_budget_reservations",
            String.class)).containsExactly("WORKOUT SETTLED 220", "WORKOUT SETTLED 220");
        assertThat(counted()).isEqualTo(2);

        // 같은 요청의 셋째 호출은 보내지 않는다.
        assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), FALLBACK)).isSameAs(FALLBACK);
        assertThat(sent).hasSize(3);
        assertSpent(2);
    }

    /** 단계마다 1 크레딧이다. 하나만 남았으면 둘째 단계는 보내지 않고 서버가 만든 답을 쓴다. */
    @Test
    void theLastCreditPaysForTheFirstStageOnly() {
        CreditFixture.fund(jdbc, trainer.getUserId(), -9);
        plan();

        assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), FALLBACK)).isSameAs(FALLBACK);

        assertThat(sent).hasSize(2);
        assertThat(counted()).isEqualTo(1);
        assertThat(CreditFixture.balance(jdbc, trainer.getUserId())).isEqualTo(new CreditFixture.Balance(0, 0, 1));
    }

    private void assertSpent(int credits) {
        assertThat(CreditFixture.balance(jdbc, trainer.getUserId()))
            .isEqualTo(new CreditFixture.Balance(10 - credits, 0, credits));
    }

    @Test
    void theGlobalCountStopsTheSecondStage() {
        plan();
        jdbc.update("UPDATE ai_request_limits SET reserved_calls = 2 WHERE bucket_key = 'GLOBAL'");

        assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), FALLBACK)).isSameAs(FALLBACK);

        assertThat(sent).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations", Integer.class)).isEqualTo(1);
    }

    @Test
    void anUnsettledFirstStageLeavesNoSecondReservation() {
        outputTokens = "0"; // 영수증이 어긋나 첫 예약이 풀리지 않는다.
        plan();

        assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), FALLBACK)).isSameAs(FALLBACK);

        assertThat(sent).hasSize(2);
        assertThat(counted()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT status FROM ai_budget_reservations", String.class)).containsExactly("UNKNOWN");
        assertSpent(1);
    }

    @Test
    void anAccountThatStoppedBeingATrainerIsRefusedBetweenTheStages() {
        plan();
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", trainer.getUserId());

        assertThat(composition.render("SUMMARY", List.of(AGENDA, ATTENDANCE), FALLBACK)).isSameAs(FALLBACK);

        assertThat(sent).hasSize(2);
        assertThat(counted()).isEqualTo(1);
    }

    private void plan() {
        aiRestClient.post().uri("/coach-plan").contentType(MediaType.APPLICATION_JSON)
            .body("{\"version\":3,\"terms\":[\"일정\"],\"selected\":true,\"topic\":\"UNKNOWN\",\"period\":\"TODAY\",\"history\":[]}")
            .exchange((request, response) -> response.getBody().readAllBytes().length);
    }

    private int counted() {
        return jdbc.queryForObject("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = 'GLOBAL'",
            Integer.class);
    }

    private ClientHttpResponse respond(MockClientHttpRequest request) throws IOException {
        String body = request.getBodyAsString(StandardCharsets.UTF_8);
        sent.add(request.getMethod() + " " + request.getURI() + " " + body);
        if (HttpMethod.GET.equals(request.getMethod())) {
            var probe = response("{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1}");
            probe.getHeaders().set("X-Fitcore-Coach-Plan-V2", "1");
            probe.getHeaders().set("X-Fitcore-Coach-Plan-V3", "1");
            return probe;
        }
        var response = response(body.contains("\"version\":4")
            ? "{\"version\":4,\"blocks\":[{\"slot\":0,\"heading\":\"수업 일정\"},{\"slot\":1,\"heading\":\"출석 현황\"}],"
                + "\"closing\":\"\"}"
            : "{\"version\":3,\"toolCalls\":[{\"name\":\"AGENDA\",\"arguments\":{\"period\":\"THIS_WEEK\"}},"
                + "{\"name\":\"ATTENDANCE\",\"arguments\":{\"period\":\"DEFAULT\"}}],\"template\":\"SUMMARY\"}");
        response.getHeaders().set("X-Fitcore-Reservation-Id", request.getHeaders().getFirst("X-Fitcore-Reservation-Id"));
        response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
        response.getHeaders().set("X-Fitcore-Input-Tokens", "200");
        response.getHeaders().set("X-Fitcore-Output-Tokens", outputTokens);
        return response;
    }

    private static MockClientHttpResponse response(String body) {
        return new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), 200);
    }

    private static CoachAskResponse part(String topic, String period, String answer) {
        return new CoachAskResponse(answer, topic, period, "AI", List.of(), List.of(), List.of());
    }
}
