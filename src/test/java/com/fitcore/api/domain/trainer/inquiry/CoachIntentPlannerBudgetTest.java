package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 권한, 횟수, 금액 원장은 실제이고 네트워크 전송만 가짜다. WORKOUT 한 번의 최대 비용은 32,768 + 1,536 x 2 = 35,840
 * 마이크로달러이고 회원 풀은 0.05달러라, 풀리지 않은 예약이 하나 있으면 다음 예약은 들어가지 않는다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-internal-token-0123456789", "ai.server.url=http://offline.invalid",
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.help.planner-enabled=true",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=1000", "fit.trainer.cost.enabled=true",
    "fit.trainer.cost.evidence.cycle=true", "fit.trainer.cost.evidence.usage=true",
    "fit.trainer.cost.evidence.prices=true", "fit.trainer.cost.evidence.paid-disabled=true",
    "fit.trainer.cost.cycle.id=coach-planner", "fit.trainer.cost.cycle.grant-usd=53",
    "fit.trainer.cost.cycle.external-usd=0", "fit.trainer.cost.cycle.qa-held-usd=15",
    "fit.trainer.cost.cycle.reserve-usd=5.30", "fit.trainer.cost.cycle.member-limit-usd=0.05",
    "fit.trainer.cost.cycle.trainer-limit-usd=4.67", "fit.trainer.cost.features.workout.model=synthetic",
    "fit.trainer.cost.features.workout.input-usd-per-million=1",
    "fit.trainer.cost.features.workout.output-usd-per-million=2"
})
@ActiveProfiles("test")
class CoachIntentPlannerBudgetTest {
    private static final List<String> CONCEPTS = List.of("PROTEIN", "TARGET");
    private static final List<String> CANDIDATES = List.of("PROTEIN_GOAL", "CALORIE_DEFICIT");
    private static final String BODY =
        "{\"version\":1,\"concepts\":[\"PROTEIN\",\"TARGET\"],\"candidates\":[\"CALORIE_DEFICIT\",\"PROTEIN_GOAL\"]}";
    private static final String CHOSEN =
        "{\"version\":1,\"toolCalls\":[{\"name\":\"PROTEIN_GOAL\",\"arguments\":{}}]}";

    @Autowired
    private CoachIntentPlanner planner;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;

    private final List<MockClientHttpRequest> sent = new ArrayList<>();
    private HttpStatus status = HttpStatus.OK;
    private String userId;

    @DynamicPropertySource
    static void currentCycle(DynamicPropertyRegistry properties) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        properties.add("fit.trainer.cost.cycle.starts-at", () -> now.minusSeconds(3600).toString());
        properties.add("fit.trainer.cost.cycle.expires-at", () -> now.plusSeconds(3600).toString());
    }

    @BeforeEach
    void setUp() throws Exception {
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call -> {
            var request = new MockClientHttpRequest(call.getArgument(1, HttpMethod.class),
                call.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    var response = new MockClientHttpResponse(CHOSEN.getBytes(StandardCharsets.UTF_8), status);
                    response.getHeaders().set("X-Fitcore-Reservation-Id",
                        getHeaders().getFirst("X-Fitcore-Reservation-Id"));
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "200");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "10");
                    return response;
                }
            };
            sent.add(request);
            return request;
        });
        login("TRAINER");
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM ai_budget_reservations");
        jdbc.update("DELETE FROM ai_request_limits");
    }

    @Test
    void aSelectionIsCountedReservedAndSettledAsOneWorkoutCall() {
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isEqualTo("PROTEIN_GOAL");

        assertThat(sent).hasSize(1);
        MockClientHttpRequest request = sent.getFirst();
        assertThat(request.getURI()).isEqualTo(URI.create("http://offline.invalid/api/ai/coach-plan"));
        assertThat(request.getBodyAsString()).isEqualTo(BODY);
        assertThat(request.getHeaders().toString()).doesNotContain(userId);
        assertThat(jdbc.queryForList(
            "SELECT CONCAT(pool, ' ', feature, ' ', status, ' ', reserved_micro, ' ', charged_micro)"
                + " FROM ai_budget_reservations", String.class)).containsExactly("MEMBER WORKOUT SETTLED 35840 220");
        assertThat(jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key IN (?, ?, ?)",
            Integer.class, "GLOBAL", "ACCOUNT:" + userId, "FEATURE:WORKOUT:" + userId)).containsExactly(1, 1, 1);
    }

    /** AI 서버에 아직 경로가 없으면(404) 예약액 전체가 묶이고, 다음 질문은 보내지도 않는다. */
    @Test
    void anUnconfirmedCallKeepsItsMoneyAndTheBudgetThenStopsTheNextOne() {
        status = HttpStatus.NOT_FOUND;
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        status = HttpStatus.OK;
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertThat(sent).hasSize(1);
        assertThat(jdbc.queryForList("SELECT status FROM ai_budget_reservations", String.class))
            .containsExactly("UNKNOWN");
    }

    @Test
    void anAccountThatIsNotATrainerSpendsNothing() {
        login("MEMBER");

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertThat(sent).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_request_limits", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations", Integer.class)).isZero();
    }

    private void login(String role) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        userId = user.getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(new PrincipalDetails(user), null, List.of()));
    }
}
