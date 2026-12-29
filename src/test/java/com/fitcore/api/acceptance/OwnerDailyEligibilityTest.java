package com.fitcore.api.acceptance;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.infrastructure.ai.AiRequestLimiter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Who may go past the personal daily AI limits: only the verified configured master, as themselves or as a role of their
 * own sandbox. Each sandbox role is counted on its own, and nobody goes past the shared money pool or the system-wide
 * limits.
 *
 * <p>Set-up: real filters, login, gates and ledgers on H2. Only the HTTP transport is replaced, so nothing leaves this
 * machine. An account gets 5 ROUTINE calls (fixed in code) and 7 AI calls a day in total. The money pool is one dollar
 * and a call holds one cent. The master's used-up day is written straight to the tables, as the release before this one
 * left it, because the master's own calls may no longer be counted. Everybody else reaches the limits by calling.
 */
@TestPropertySource(properties = {
    "fit.trainer.cost.features.routine.model=synthetic", "fit.trainer.cost.features.routine.max-input=500",
    "fit.trainer.cost.features.routine.max-output=500", "fit.trainer.cost.features.routine.input-usd-per-million=10",
    "fit.trainer.cost.features.routine.output-usd-per-million=10",
    "fit.trainer.cost.cycle.member-limit-usd=1.00",
    "ai.paid.account-per-day=" + OwnerDailyEligibilityTest.TOTAL_PER_DAY,
    "ai.paid.global-per-day=" + OwnerDailyEligibilityTest.SYSTEM_PER_DAY,
    // The support class raises only the per-user limit. The default of 60 would answer with the same error code.
    "ai.limits.global-per-minute=" + OwnerDailyEligibilityTest.INSTANCE_PER_MINUTE})
class OwnerDailyEligibilityTest extends SandboxPaidSupport {
    static final int TOTAL_PER_DAY = 7;
    static final int SYSTEM_PER_DAY = 500;
    static final int INSTANCE_PER_MINUTE = 500;
    private static final int ROUTINE_PER_DAY = 5;
    private static final long POOL_MICRO = 1_000_000;
    private static final long CALL_MICRO = 10_000;

    private static final String PREVIEW = "/api/ai/generate-routine";
    private static final String GENERATE = "/api/routines/generate";
    private static final String USAGE = "/api/trainer/ai-budget/me";
    private static final String ROUTINE_ANSWER = """
        {"routineDraftId":"synthetic","generationStatus":"success","statusReasonCode":"none","isFallback":false,
         "summaryTitle":"루틴","rationaleSummary":["운동"],"totalEstimatedTime":20,"warnings":[],"routineBlocks":[
         {"order":1,"exerciseId":"47","exerciseName":"푸시업","primaryMuscles":["chest"],"equipmentType":"BODYWEIGHT",
          "defaultRestSec":90,"exerciseRationale":"운동","substitutionCandidates":[],"prescription":[{"setIndex":1,
          "setType":"working","targetReps":10,"targetWeightKg":null,"targetRir":2,"targetRestSec":90}]}]}
        """;

    @Autowired AiBudgetService money;
    @Autowired AiRequestLimiter instanceLimiter;

    /** The database lives as long as the context, so each test starts its own day and its own spending. */
    @BeforeEach
    void startAnUnusedDay() {
        for (String table : List.of("ai_dispatch_claims", "ai_budget_reservations", "ai_request_limits")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    /** Answers a real routine, not a fallback, and only for a call that holds money in the shared pool at that moment. */
    @BeforeEach
    void answerInsteadOfTheProvider() throws Exception {
        when(aiRequestFactory.createRequest(any(URI.class), any(HttpMethod.class))).thenAnswer(invocation ->
            new MockClientHttpRequest(invocation.getArgument(1, HttpMethod.class), invocation.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() {
                    String answer = switch (getURI().getPath()) {
                        case PREVIEW -> ROUTINE_ANSWER;
                        case "/api/ai/parse-diet" -> "{\"items\":[]}";
                        default -> throw new AssertionError("Unexpected external route");
                    };
                    sent.add(getURI().getPath());
                    String id = getHeaders().getFirst("X-Fitcore-Reservation-Id");
                    assertThat(jdbc.update("INSERT INTO ai_dispatch_claims (reservation_id) SELECT reservation_id"
                        + " FROM ai_budget_reservations WHERE reservation_id = ? AND status = 'HELD'"
                        + " AND pool = 'MEMBER' AND reserved_micro = ?", id, CALL_MICRO))
                        .as("Money is held before anything is sent").isOne();
                    var response = new MockClientHttpResponse(answer.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    response.getHeaders().set("X-Fitcore-Reservation-Id", id);
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "7");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "4");
                    return response;
                }
            });
    }

    private static final int CREDITS_GIVEN = 10_000;

    /** So that only the limits can stop the ordinary trainer and the ordinary member. */
    @BeforeEach
    void payForTheOrdinaryAccounts() throws Exception {
        connect(trainer, member);
        giveCredits(trainer, CREDITS_GIVEN);
    }

    // ---------------------------------------------------------------- the master

    /** Control: the same call and the same stub with an unused day. */
    @ParameterizedTest
    @ValueSource(strings = {PREVIEW, GENERATE})
    void theMasterWithAnUnusedDayGetsARealRoutine(String route) throws Exception {
        expectOneDispatch(owner, route);
    }

    @ParameterizedTest
    @ValueSource(strings = {PREVIEW, GENERATE})
    void theMasterAtBothPersonalLimitsStillGetsOneRealRoutine(String route) throws Exception {
        useUpTheMastersDay();
        expectOneDispatch(owner, route);
    }

    @Test
    void theMastersUsageIsUnlimitedAndNotBlockedByPersonalLimits() throws Exception {
        useUpTheMastersDay();
        owner.call(get(USAGE)).andExpect(status().isOk())
            .andExpect(jsonPath("$.unlimited").value(true))
            .andExpect(jsonPath("$.quotaScope").value("MASTER"))
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.blockReason").isEmpty());
    }

    /** A linked login is as good as the configured one, but only while the configured one belongs to the account. */
    @Test
    void theExemptionEndsWhenTheConfiguredLoginLeavesTheAccount() throws Exception {
        useUpTheMastersDay();
        var user = users.findById(owner.id).orElseThrow();
        var google = socialAccounts.saveAndFlush(SocialAccountEntity.builder()
            .user(user).provider("google").providerId("synthetic-" + UUID.randomUUID()).build());
        Actor linked = new Actor(user, google.getId());
        expectOneDispatch(linked, GENERATE);

        assertThat(jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", H2_SUBJECT))
            .isOne();
        expectNobodyToPay(linked, routine(GENERATE));
        expectOrdinaryScope(linked);
    }

    // ---------------------------------------------------------------- the sandbox

    @Test
    void eachSandboxRoleGoesPastTheStandardRoutineLimitOnItsOwnCounts() throws Exception {
        useUpTheMastersDay();
        List<String> mastersCounts = countsNaming(owner);
        JsonNode mastersLimits = usage(owner).required("limits");
        List<Persona> roles = personas();
        assertThat(roles).hasSize(11);

        for (int turn = 0; turn < roles.size(); turn++) {
            for (int call = 0; call <= ROUTINE_PER_DAY; call++) {
                expectOneDispatch(roles.get(turn), GENERATE);
            }
            for (int other = 0; other < roles.size(); other++) {
                assertThat(used(roles.get(other), "ROUTINE")).as("%s after %s", roles.get(other).key, roles.get(turn).key)
                    .isEqualTo(other <= turn ? ROUTINE_PER_DAY + 1 : 0);
            }
        }

        assertThat(countsNaming(owner)).as("The master is not charged for any of it").isEqualTo(mastersCounts);
        assertThat(usage(owner).required("limits")).isEqualTo(mastersLimits);
        assertThat(systemCount()).as("The system-wide limit counts all of it").isEqualTo(11 * (ROUTINE_PER_DAY + 1));
    }

    @Test
    void eachSandboxRoleHasItsOwnDailyCountThatNeitherTheMasterNorAResetChanges() throws Exception {
        expectOneDispatch(owner, GENERATE);
        for (Persona role : List.of(coach, first, second)) {
            assertThat(used(role, "ROUTINE")).as("The master's own call is not %s's", role.key).isZero();
        }

        goPastTheDayByCalling(first);
        for (Persona role : List.of(coach, first, second)) {
            assertThat(usage(role).required("blockReason").isNull()).as("%s is not blocked", role.key).isTrue();
        }
        List<String> counts = countsNaming(first);
        reset().andExpect(status().isOk());
        assertThat(countsNaming(first)).as("A reset gives no count back").isEqualTo(counts);
        first.call(diet()).andExpect(status().isOk());
        assertThat(counted(first, "ACCOUNT")).isEqualTo(TOTAL_PER_DAY + 2);
        goPastTheDayByCalling(second);
        goPastTheDayByCalling(coach);
        expectOneDispatch(owner, GENERATE);
    }

    @Test
    void sandboxUsageNamesItsOwnScopeAndIsUnlimited() throws Exception {
        useUpTheMastersDay();
        for (Persona role : personas()) {
            JsonNode usage = usage(role);
            assertThat(usage.path("quotaScope").asText()).as("%s", role.key).isEqualTo(scopeOf(role));
            assertThat(usage.path("unlimited").asBoolean()).isTrue();
            assertThat(usage.required("blockReason").isNull()).as("The master's used-up day is not %s's", role.key)
                .isTrue();
            assertThat(limit(usage, "ROUTINE").required("limit").asInt()).isEqualTo(ROUTINE_PER_DAY);
            assertThat(limit(usage, "ROUTINE").required("remaining").asInt()).isEqualTo(ROUTINE_PER_DAY);
        }
    }

    // ---------------------------------------------------------------- everybody else

    @Test
    void anOrdinaryMemberAndTrainerStayInsideTheStandardLimits() throws Exception {
        for (Actor ordinary : List.of(member, trainer)) {
            expectStandardLimitsOnly(ordinary);
        }
        // 5 routines and 2 diets each. Nothing the limits refused was paid for.
        long spent = 2 * (5 * 30 + 2 * 20);
        assertThat(CreditFixture.balance(jdbc, trainer.id))
            .isEqualTo(new CreditFixture.Balance(CREDITS_GIVEN - spent, 0, spent));
    }

    @Test
    void aDelegatedAdminHasNoExemptionAndNobodyToPay() throws Exception {
        String role = "/api/admin/accounts/" + member.id + "/role";
        owner.call(submit(role, json.createObjectNode().put("role", "ADMIN"))).andExpect(status().isNoContent());
        Actor delegate = new Actor(users.findById(member.id).orElseThrow(),
            socialAccounts.findByUserUserId(member.id).getFirst().getId());
        expectRole(delegate, "ADMIN");
        delegate.call(get("/api/admin/audit-logs")).andExpect(status().isOk()); // the delegation is really in force

        expectNoAiAtAll(delegate);
    }

    /** What a hand-edited row or an admin from before the configured master would look like. */
    @Test
    void anAdminRoleWithoutAnyVerificationHasNoExemptionAndNobodyToPay() throws Exception {
        assertThat(jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN', role = 'ROLE_ADMIN' WHERE user_id = ?",
            member.id)).isOne();
        expectNoAiAtAll(member);
    }

    // ---------------------------------------------------------------- limits nobody goes past

    @Test
    void theMasterTakesTheLastSystemWideCallAndNoMore() throws Exception {
        useUpTheMastersDay();
        setSystemCount(SYSTEM_PER_DAY - 1);
        expectOneDispatch(owner, GENERATE);
        assertThat(systemCount()).isEqualTo(SYSTEM_PER_DAY);

        for (Actor actor : List.of(owner, coach, first, second, member)) {
            expectOverLimit(actor, routine(GENERATE));
            assertThat(usage(actor).required("blockReason").asText()).isEqualTo("AI_RATE_LIMIT");
        }
        assertThat(systemCount()).isEqualTo(SYSTEM_PER_DAY);
    }

    @Test
    void theMasterTakesTheLastCentAndNoMore() throws Exception {
        useUpTheMastersDay();
        long held = ROUTINE_PER_DAY * CALL_MICRO;
        String rest = money.reserve(UUID.randomUUID().toString(), "MEMBER", "ROUTINE").reservationId();
        assertThat(jdbc.update("UPDATE ai_budget_reservations SET reserved_micro = ? WHERE reservation_id = ?",
            POOL_MICRO - held - CALL_MICRO, rest)).isOne();
        expectOneDispatch(owner, GENERATE);

        var spending = spending();
        for (Actor actor : List.of(owner, coach, first, second, member)) {
            actor.call(routine(GENERATE)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI_PAID_UNAVAILABLE"));
        }
        assertThat(sent).hasSize(1);
        assertThat(spending()).isEqualTo(spending);
        assertThat(CreditFixture.balance(jdbc, trainer.id)).as("The member's refused call cost no credits")
            .isEqualTo(CreditFixture.Balance.of(CREDITS_GIVEN));
    }

    /** The limiter lives in memory for a real minute, so the context cannot be used again. */
    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void theMasterWaitsLikeEverybodyElseWhenTheInstanceIsBusy() throws Exception {
        useUpTheMastersDay();
        expectOneDispatch(owner, GENERATE);
        fillTheInstanceMinute();

        var before = financialRows();
        for (Actor actor : List.of(owner, coach, first, second, member)) {
            String seconds = expectOverLimit(actor, routine(GENERATE)).andReturn().getResponse()
                .getHeader(HttpHeaders.RETRY_AFTER);
            assertThat(Integer.parseInt(seconds)).as("The rolling minute refused it, not the day").isBetween(1, 60);
        }
        assertThat(financialRows()).isEqualTo(before);
    }

    // ---------------------------------------------------------------- calls

    private static MockHttpServletRequestBuilder routine(String route) {
        return post(route).contentType(MediaType.APPLICATION_JSON).content("""
            {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal","timeAvailableMin":30,
             "goal":"strength"}
            """);
    }

    private static MockHttpServletRequestBuilder diet() {
        return post("/api/ai/parse-diet").contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"synthetic\"}");
    }

    /** One request out, one settled hold and one system-wide count. A fallback routine is also a 200, so 200 is not enough. */
    private void expectOneDispatch(Actor actor, String route) throws Exception {
        int calls = sent.size();
        int settled = settled();
        int system = systemCount();
        actor.call(routine(route)).andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("success"))
            .andExpect(jsonPath("$.isFallback").value(false))
            .andExpect(jsonPath("$.routineBlocks[0].exerciseId").value("47"));
        assertThat(sent).hasSize(calls + 1).last().isEqualTo(PREVIEW);
        assertThat(settled()).isEqualTo(settled + 1);
        assertThat(systemCount()).isEqualTo(system + 1);
    }

    /** Refused before anything was sent, held or counted. */
    private ResultActions expectOverLimit(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        return expectRefused(actor, request).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
    }

    private void expectNobodyToPay(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        expectRefused(actor, request).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("AI_TRAINER_REQUIRED"));
    }

    private ResultActions expectRefused(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        int calls = sent.size();
        int system = systemCount();
        var spending = spending();
        ResultActions refused = actor.call(request);
        assertThat(sent).hasSize(calls);
        assertThat(systemCount()).isEqualTo(system);
        assertThat(spending()).isEqualTo(spending);
        return refused;
    }

    /** Five routines, then two of the ten diet calls: the routine limit and the daily total, each reached by calling. */
    private void useUpTheDayByCalling(Actor actor) throws Exception {
        for (int call = 0; call < ROUTINE_PER_DAY; call++) {
            expectOneDispatch(actor, GENERATE);
        }
        expectOverLimit(actor, routine(PREVIEW));
        expectOverLimit(actor, routine(GENERATE));
        for (int call = ROUTINE_PER_DAY; call < TOTAL_PER_DAY; call++) {
            actor.call(diet()).andExpect(status().isOk());
        }
        expectOverLimit(actor, diet());
    }

    /** Past the routine limit, then past the daily total. */
    private void goPastTheDayByCalling(Persona role) throws Exception {
        for (int call = 0; call <= ROUTINE_PER_DAY; call++) {
            expectOneDispatch(role, GENERATE);
        }
        for (int call = ROUTINE_PER_DAY + 1; call <= TOTAL_PER_DAY; call++) {
            role.call(diet()).andExpect(status().isOk());
        }
        assertThat(counted(role, "ACCOUNT")).isEqualTo(TOTAL_PER_DAY + 1);
    }

    private void expectStandardLimitsOnly(Actor actor) throws Exception {
        expectOrdinaryScope(actor);
        useUpTheDayByCalling(actor);
        expectOrdinaryScope(actor);
        expectNoSandboxAllowance(actor);
    }

    private void expectNoAiAtAll(Actor actor) throws Exception {
        expectOrdinaryScope(actor);
        for (var request : List.of(routine(PREVIEW), routine(GENERATE), diet())) {
            expectNobodyToPay(actor, request);
        }
        expectNoNumbers(actor, "AI_TRAINER_REQUIRED");
        expectNoSandboxAllowance(actor);
    }

    private void expectNoSandboxAllowance(Actor actor) throws Exception {
        int calls = sent.size();
        for (Persona role : List.of(coach, first, second)) {
            withHeader(actor, role.key.name(), routine(GENERATE)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
        }
        assertThat(sent).hasSize(calls);
    }

    // ---------------------------------------------------------------- usage

    private JsonNode usage(Actor actor) throws Exception {
        return body(actor.call(get(USAGE)).andExpect(status().isOk()));
    }

    /** The name of the ordinary scope is not part of this contract. It only must not claim one of the others. */
    private void expectOrdinaryScope(Actor actor) throws Exception {
        JsonNode usage = usage(actor);
        assertThat(usage.path("unlimited").asBoolean()).isFalse();
        assertThat(usage.path("quotaScope").asText())
            .isNotIn("MASTER", "SANDBOX", "SANDBOX_TRAINER", "SANDBOX_MEMBER");
    }

    private int used(Actor actor, String feature) throws Exception {
        return limit(usage(actor), feature).required("used").asInt();
    }

    private static JsonNode limit(JsonNode usage, String feature) {
        for (JsonNode limit : usage.required("limits")) {
            if (feature.equals(limit.required("feature").asText())) {
                return limit;
            }
        }
        throw new AssertionError("Unexpected feature");
    }

    // ---------------------------------------------------------------- ledgers

    /** 5/5 routines whose money is still held, and the personal total at its limit. */
    private void useUpTheMastersDay() {
        for (int call = 0; call < ROUTINE_PER_DAY; call++) {
            money.reserve(UUID.randomUUID().toString(), "MEMBER", "ROUTINE");
        }
        count("FEATURE:ROUTINE:" + owner.id, owner.id, ROUTINE_PER_DAY);
        count("ACCOUNT:" + owner.id, owner.id, TOTAL_PER_DAY);
        setSystemCount(0);
    }

    private void setSystemCount(int calls) {
        jdbc.update("DELETE FROM ai_request_limits WHERE bucket_key = 'GLOBAL'");
        count("GLOBAL", null, calls);
    }

    private void count(String bucket, String userId, int calls) {
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, user_id, reserved_calls)"
            + " VALUES (?, ?, ?, ?)", bucket, today(), userId, calls);
    }

    private int systemCount() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(reserved_calls), 0) FROM ai_request_limits"
            + " WHERE bucket_key = 'GLOBAL'", Integer.class);
    }

    private int settled() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations WHERE status = 'SETTLED'",
            Integer.class);
    }

    private List<String> countsNaming(Actor actor) {
        return jdbc.queryForList("SELECT * FROM ai_request_limits WHERE user_id = ? OR bucket_key LIKE ?"
            + " ORDER BY bucket_key", actor.id, "%" + actor.id + "%").stream().map(Object::toString).toList();
    }

    private List<Object> spending() {
        var rows = financialRows();
        return new ArrayList<>(List.of(rows.get("ai_budget_reservations"), rows.get("ai_dispatch_claims"),
            rows.get("trainer_credit_accounts"), rows.get("trainer_credit_charges")));
    }

    /** Other people's requests, given straight to the limiter. */
    private void fillTheInstanceMinute() throws IOException {
        int accepted = 0;
        boolean open = true;
        while (open) {
            String somebody = "synthetic-" + UUID.randomUUID();
            var request = new MockHttpServletRequest("POST", "/api/ai/parse-diet");
            request.setUserPrincipal(() -> somebody);
            open = instanceLimiter.preHandle(request, new MockHttpServletResponse(), this);
            assertThat(accepted++).as("The instance limit must close").isLessThanOrEqualTo(INSTANCE_PER_MINUTE);
        }
    }
}
