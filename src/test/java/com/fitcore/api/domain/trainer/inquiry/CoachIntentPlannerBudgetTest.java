package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.SocketTimeoutException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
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
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxService;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;

/**
 * 권한, 준비 확인, 횟수, 선불 원장은 실제이고 네트워크 전송만 가짜다. WORKOUT 한 번의 최대 비용은 32,768 + 1,536 x 2 =
 * 35,840 마이크로달러이고 승인 금액은 0.05달러라, 풀리지 않은 예약이 하나 있으면 다음 예약은 들어가지 않는다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=" + CoachIntentPlannerBudgetTest.TOKEN, "ai.server.url=http://offline.invalid",
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.help.planner-enabled=true",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=1000", "fit.trainer.cost.enabled=true",
    "fit.trainer.cost.mode=PREPAID", "fit.trainer.cost.prepaid.available-usd=0.05",
    "fit.trainer.cost.evidence.prepaid-approved=true", "fit.trainer.cost.evidence.autoreload-disabled=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.features.workout.model=synthetic",
    "fit.trainer.cost.features.workout.input-usd-per-million=1",
    "fit.trainer.cost.features.workout.output-usd-per-million=2",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CoachIntentPlannerBudgetTest.MASTER_SUBJECT
})
@ActiveProfiles("test")
class CoachIntentPlannerBudgetTest {
    static final String TOKEN = "synthetic-internal-token-0123456789";
    static final String MASTER_SUBJECT = "synthetic-master-planner-test";
    private static final String PROBE = "GET http://offline.invalid/internal/ai/paid-readiness";
    private static final String PLAN = "POST http://offline.invalid/api/ai/coach-plan";
    private static final String CAPABLE = "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1}";
    private static final List<String> CONCEPTS = List.of("PROTEIN", "TARGET");
    private static final List<String> CANDIDATES = List.of("PROTEIN_GOAL", "CALORIE_DEFICIT");
    private static final String BODY =
        "{\"version\":1,\"concepts\":[\"PROTEIN\",\"TARGET\"],\"candidates\":[\"CALORIE_DEFICIT\",\"PROTEIN_GOAL\"]}";
    private static final String CHOSEN =
        "{\"version\":1,\"toolCalls\":[{\"name\":\"PROTEIN_GOAL\",\"arguments\":{}}]}";

    @Autowired
    private CoachIntentPlanner planner;
    @Autowired
    private OwnerSandboxService sandboxes;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private AiBudgetService budget;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;

    private final List<MockClientHttpRequest> sent = new ArrayList<>();
    private int probeStatus = 200;
    private String probeBody = CAPABLE;
    private boolean probeTimesOut;
    @Autowired
    private org.springframework.context.ApplicationContext context;
    private boolean semanticCapable;
    private String selectedBody = CHOSEN;
    private int planStatus = 200;
    private UserProfileEntity trainer;

    @BeforeEach
    void setUp() throws Exception {
        // 선불 주기의 날짜는 고정이라 시각도 그 안에 고정한다.
        ReflectionTestUtils.setField(budget, "clock",
            Clock.fixed(Instant.parse("2026-12-30T00:00:00Z"), ZoneOffset.UTC));
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call -> {
            HttpMethod method = call.getArgument(1);
            var request = new MockClientHttpRequest(method, call.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    sent.add(this);
                    if (method == HttpMethod.GET) {
                        if (probeTimesOut) throw new SocketTimeoutException("probe");
                        var probe = response(probeBody, probeStatus);
                        if (semanticCapable) probe.getHeaders().set("X-Fitcore-Coach-Plan-V2", "1");
                        return probe;
                    }
                    var response = response(selectedBody, planStatus);
                    response.getHeaders().set("X-Fitcore-Reservation-Id",
                        getHeaders().getFirst("X-Fitcore-Reservation-Id"));
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "200");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "10");
                    return response;
                }
            };
            return request;
        });
        trainer = account("TRAINER");
        CreditFixture.fund(jdbc, trainer.getUserId(), 10);
        login(new PrincipalDetails(trainer));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", MASTER_SUBJECT);
        jdbc.update("DELETE FROM ai_budget_reservations");
        jdbc.update("DELETE FROM ai_request_limits");
    }

    @Test
    void semanticPlanningNeedsV2ReceiptAndRemainsOneSettledCall() {
        var gate = context.getBean("paidAiReadiness");
        ReflectionTestUtils.setField(gate, "semanticEnabled", true);
        try {
            String question = "이번 달 출석률 알려줘";
            selectedBody = """
                {"version":2,"toolCalls":[{"name":"ATTENDANCE","arguments":{"period":"THIS_MONTH"}}]}
                """;
            assertThat(planner.interpret(question, true, null, null)).isNull();
            assertThat(lines()).containsExactly(PROBE);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations", Integer.class)).isZero();
            semanticCapable = true;
            assertThat(planner.interpret(question, true, null, null))
                .containsExactly(new CoachIntentPlanner.Tool(CoachIntent.Topic.ATTENDANCE, CoachIntent.Period.THIS_MONTH));
            assertThat(lines()).containsExactly(PROBE, PROBE, PLAN);
            assertThat(sent.getLast().getBodyAsString()).doesNotContain(question, trainer.getUserId(), "candidates")
                .contains("\"version\":2", "\"selected\":true", "\"terms\":");
            assertThat(jdbc.queryForList("SELECT status FROM ai_budget_reservations", String.class))
                .containsExactly("SETTLED");
        } finally {
            ReflectionTestUtils.setField(gate, "semanticEnabled", false);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"version\":2,\"toolCalls\":[{\"name\":\"AGENDA\",\"arguments\":{\"period\":\"DEFAULT\",\"id\":\"x\"}}]}",
        "{\"version\":2,\"toolCalls\":[{\"name\":\"ATTENDANCE\",\"arguments\":{\"period\":\"THIS_WEEK_MON\"}}]}",
        "{\"version\":2,\"toolCalls\":[{\"name\":\"ADMIN\",\"arguments\":{\"period\":\"DEFAULT\"}}]}",
        "{\"version\":2,\"toolCalls\":[{\"name\":\"AGENDA\",\"name\":\"AGENDA\",\"arguments\":{\"period\":\"TODAY\"}}]}",
        "{\"version\":2,\"toolCalls\":[{\"name\":\"UNKNOWN\",\"arguments\":{\"period\":\"DEFAULT\"}}]}"
    })
    void untrustedResponsesDoNotBecomeToolCalls(String raw) {
        assertThat(CoachIntentPlanner.decode(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8))).isEmpty();
    }

    @Test
    void theHostIsProbedFirstAndASelectionIsThenOneSettledWorkoutCall() {
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isEqualTo("PROTEIN_GOAL");

        assertThat(lines()).containsExactly(PROBE, PLAN);
        MockClientHttpRequest probe = sent.getFirst();
        assertThat(probe.getHeaders().get("X-Fitcore-Coach-Plan")).containsExactly("1");
        assertThat(probe.getHeaders().get("X-Fitcore-Internal-Token")).containsExactly(TOKEN);
        assertThat(probe.getHeaders().get("X-Fitcore-Reservation-Id")).isNull();
        assertThat(probe.getBodyAsString()).isEmpty();
        MockClientHttpRequest plan = sent.getLast();
        assertThat(plan.getBodyAsString()).isEqualTo(BODY);
        assertThat(plan.getHeaders().get("X-Fitcore-Coach-Plan")).isNull();
        assertThat(probe.getHeaders().toString() + plan.getHeaders()).doesNotContain(trainer.getUserId());
        assertThat(jdbc.queryForList(
            "SELECT CONCAT(pool, ' ', feature, ' ', status, ' ', reserved_micro, ' ', charged_micro)"
                + " FROM ai_budget_reservations", String.class)).containsExactly("MEMBER WORKOUT SETTLED 35840 220");
        assertThat(List.of(counted("GLOBAL"), counted("ACCOUNT:" + trainer.getUserId()),
            counted("FEATURE:WORKOUT:" + trainer.getUserId()))).containsExactly(1, 1, 1);
    }

    /** 앞의 다섯은 유료 준비는 됐지만 도구 선택 경로가 없는 AI 서버의 답이다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"paidReady\":true,\"readyFeatures\":[\"ROUTINE\",\"DIET\",\"WORKOUT\",\"SUPPLEMENT\"]}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":null}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":0}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":2}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachplanversion\":1}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":\"1\"}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1.0}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":true}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":[1]}",
        "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":2,\"coachPlanVersion\":1}",
        "{\"paidReady\":true,\"readyFeatures\":[\"ROUTINE\",\"DIET\",\"SUPPLEMENT\"],\"coachPlanVersion\":1}",
        "{\"paidReady\":true,\"readyFeatures\":[],\"coachPlanVersion\":1}",
        "{\"paidReady\":false,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1}",
        "{\"coachPlanVersion\":1}", "", "not json"
    })
    void withoutAnExactCapabilityNothingIsDispatchedReservedOrCounted(String answer) {
        probeBody = answer;

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertOnlyProbed();
        // 답을 기억하지 않으므로 AI 서버가 바뀌면 바로 쓸 수 있다.
        probeBody = CAPABLE;
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isEqualTo("PROTEIN_GOAL");
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 302, 401, 403, 404, 500, 503})
    void aHostThatDoesNotAnswerTheProbeWith200CostsNothing(int status) {
        probeStatus = status;

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertOnlyProbed();
    }

    @Test
    void aProbeTimeoutCostsNothing() {
        probeTimesOut = true;

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertOnlyProbed();
    }

    @Test
    void anUnconfirmedCallKeepsItsMoneyAndThePrepaidCeilingThenStopsTheNextOne() {
        planStatus = 500;
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        // 같은 요청의 두 번째 호출은 금액과 상관없이 막히므로 새 요청으로 부른다.
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        planStatus = 200;
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertThat(lines()).containsExactly(PROBE, PLAN, PROBE);
        // 두 번째도 횟수까지는 통과했다. 막은 것은 금액 원장이다.
        assertThat(counted("GLOBAL")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT status FROM ai_budget_reservations", String.class))
            .containsExactly("UNKNOWN");
        // 확인하지 못한 첫 호출은 크레딧도 쓴 것으로 남고, 보내지 않은 둘째 호출은 쓰지 않는다.
        assertThat(CreditFixture.balance(jdbc, trainer.getUserId())).isEqualTo(new CreditFixture.Balance(9, 0, 1));
    }

    @Test
    void aTrainerWithoutCreditsIsRefusedBeforeAnythingIsCounted() {
        CreditFixture.fund(jdbc, trainer.getUserId(), -10);

        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();

        assertThat(lines()).doesNotContain(PLAN);
        assertNothingSpent();
    }

    @Test
    void anAccountThatIsNotATrainerIsNotEvenProbed() {
        login(new PrincipalDetails(account("MEMBER")));
        assertRefusedWithoutAnyRequest();
    }

    // ---------------------------------------------------------------- 소유자 샌드박스와 공개 데모

    @Test
    void theOwnersSyntheticTrainerSelectsUnderItsOwnCount() {
        UserProfileEntity owner = account("ADMIN");
        SandboxPrincipal persona = persona(owner, SandboxPersona.TRAINER);
        login(persona);
        // 역할만 ADMIN 이고 확인된 소유자가 아니면 크레딧 없이 부를 수 없다.
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();
        assertThat(lines()).doesNotContain(PLAN);
        assertNothingSpent();
        sent.clear();

        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            UUID.randomUUID().toString(), owner.getUserId(), MASTER_SUBJECT);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isEqualTo("PROTEIN_GOAL");

        assertThat(lines()).containsExactly(PROBE, PLAN);
        assertThat(sent.getLast().getBodyAsString()).isEqualTo(BODY);
        assertThat(counted("ACCOUNT:" + persona.getUser().getUserId())).isEqualTo(1);
        assertThat(counted("ACCOUNT:" + owner.getUserId())).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM ai_budget_reservations", String.class))
            .containsExactly("SETTLED");
        // 소유자의 합성 트레이너는 크레딧 없이 부른다.
        assertThat(CreditFixture.balance(jdbc, persona.getUser().getUserId())).isEqualTo(CreditFixture.Balance.of(0));
        assertThat(CreditFixture.balance(jdbc, trainer.getUserId())).isEqualTo(CreditFixture.Balance.of(10));
    }

    /** 앞의 둘은 역할과 상태만 보면 통과하는 계정이다. */
    @Test
    void aSandboxLoginForAnyOtherAccountIsRefused() {
        UserProfileEntity owner = account("ADMIN");
        login(new SandboxPrincipal(trainer, owner.getUserId()));
        assertRefusedWithoutAnyRequest();

        SandboxPrincipal foreign = persona(account("ADMIN"), SandboxPersona.TRAINER);
        login(new SandboxPrincipal(foreign.getUser(), owner.getUserId()));
        assertRefusedWithoutAnyRequest();

        login(persona(owner, SandboxPersona.MEMBER_1));
        assertRefusedWithoutAnyRequest();

        login(persona(owner, SandboxPersona.TRAINER));
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", owner.getUserId());
        assertRefusedWithoutAnyRequest();
    }

    @Test
    void thePublicDemoIsRefusedEvenWithAnActiveTrainerRow() {
        // 크레딧이 없어서가 아니라 데모라서 거부된다.
        jdbc.update("DELETE FROM trainer_credit_accounts WHERE trainer_id = ?", trainer.getUserId());
        jdbc.update("UPDATE user_profiles SET user_id = ? WHERE user_id = ?", JwtFilter.DEMO_USER_ID,
            trainer.getUserId());
        CreditFixture.fund(jdbc, JwtFilter.DEMO_USER_ID, 10);
        ReflectionTestUtils.setField(trainer, "userId", JwtFilter.DEMO_USER_ID);
        assertThat(access.activeTrainer(JwtFilter.DEMO_USER_ID)).isTrue();
        login(new PrincipalDetails(trainer));

        assertRefusedWithoutAnyRequest();
    }

    private void assertRefusedWithoutAnyRequest() {
        assertThat(planner.select(CONCEPTS, CANDIDATES)).isNull();
        assertThat(sent).isEmpty();
        assertNothingSpent();
    }

    private void assertOnlyProbed() {
        assertThat(lines()).containsExactly(PROBE);
        assertNothingSpent();
    }

    private void assertNothingSpent() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_request_limits", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations", Integer.class)).isZero();
    }

    private List<String> lines() {
        return sent.stream().map(request -> request.getMethod() + " " + request.getURI()).toList();
    }

    private int counted(String bucket) {
        return jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = ?", Integer.class,
            bucket).stream().mapToInt(Integer::intValue).sum();
    }

    private static MockClientHttpResponse response(String body, int status) {
        return new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
    }

    private UserProfileEntity account(String role) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, user.getUserId());
        return user;
    }

    /** 합성 계정 표시를 붙인 뒤 SandboxFilter 가 쓰는 것과 같은 방법으로 로그인을 받는다. */
    private SandboxPrincipal persona(UserProfileEntity owner, SandboxPersona key) {
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?",
            owner.getUserId(), key.name(), account(key.getRole().name()).getUserId());
        return sandboxes.principal(owner.getUserId(), key);
    }

    private static void login(PrincipalDetails principal) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}
