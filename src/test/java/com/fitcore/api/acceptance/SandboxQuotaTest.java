package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiException;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiRoute;
import com.fitcore.api.domain.trainer.paid.PaidAiUsage.QuotaScope;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The verified owner's eleven synthetic accounts have no individual limit: daily total, per feature or per minute. Real
 * sign-in, filters, limiter, gate and ledgers. Two calls a minute is the individual limit here.
 */
@TestPropertySource(properties = "ai.limits.user-per-minute=2")
class SandboxQuotaTest extends SandboxPaidSupport {
    private static final int GLOBAL_PER_DAY = 10_000;
    private static final int CALLS = 3;

    @Autowired TrainerAccess access;
    @Autowired PaidAiGate gate;

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void allElevenGoPastEveryIndividualLimitAndEachCallIsCountedForItsOwnAccount() throws Exception {
        assertThat(personas()).hasSize(11);
        personas().forEach(this::useEverything);
        long held = reservations();
        int system = systemCount();

        for (Persona persona : personas()) {
            for (int call = 0; call < CALLS; call++) {
                askAi(persona).andExpect(status().isOk());
            }
            expectUsage(persona, scopeOf(persona), "DIET", 10, 10 + CALLS, 10);
            persona.call(get(USAGE)).andExpect(jsonPath("$.blockReason").isEmpty())
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.limits.length()").value(5));
        }

        for (Persona persona : personas()) {
            assertThat(counted(persona, "ACCOUNT")).as(persona.key.name()).isEqualTo(100 + CALLS);
            assertThat(counted(persona, "FEATURE:DIET")).as(persona.key.name()).isEqualTo(10 + CALLS);
        }
        assertThat(sent).hasSize(11 * CALLS);
        assertThat(reservations()).as("Every call still reserves money").isEqualTo(held + 11 * CALLS);
        assertThat(systemCount()).as("Every call still takes one from the global cap").isEqualTo(system + 11 * CALLS);
        for (Actor real : List.of(owner, trainer, member)) {
            assertThat(counted(real, "ACCOUNT")).as("Nothing is charged to a real account").isZero();
        }
        for (Persona persona : personas()) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_credit_accounts WHERE trainer_id = ?",
                Integer.class, persona.id)).as("%s needs no credits", persona.key).isZero();
        }
    }

    /** The synthetic calls neither use nor need credits. The real ones are paid by the real trainer. */
    @Test
    void realAccountsStayLimitedBesideTheSandbox() throws Exception {
        connect(trainer, member);
        connect(otherTrainer, otherMember);
        giveCredits(trainer, 100);
        giveCredits(otherTrainer, 100);
        int charges = charges();
        for (Persona persona : List.of(coach, first)) {
            for (int call = 0; call < CALLS; call++) {
                askAi(persona).andExpect(status().isOk());
            }
        }
        assertThat(charges()).isEqualTo(charges);

        expectUsage(trainer, "ACCOUNT", "DIET", 10, 0, 10);
        expectNoNumbers(member, null);
        for (Actor real : List.of(trainer, member)) {
            askAi(real).andExpect(status().isOk());
            askAi(real).andExpect(status().isOk());
            askAi(real).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
            assertThat(counted(real, "FEATURE:DIET")).isEqualTo(2);
        }
        assertThat(charges()).isEqualTo(charges + 4);
        assertThat(CreditFixture.balance(jdbc, trainer.id)).isEqualTo(new CreditFixture.Balance(20, 0, 80));

        useEverything(otherTrainer);
        useEverything(otherMember);
        expectUsage(otherTrainer, "ACCOUNT", "DIET", 10, 10, 0);
        expectNoNumbers(otherMember, "AI_RATE_LIMIT");
        for (Actor real : List.of(otherTrainer, otherMember)) {
            askAi(real).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
            assertThat(counted(real, "FEATURE:DIET")).isEqualTo(10);
        }
        assertThat(CreditFixture.balance(jdbc, otherTrainer.id)).isEqualTo(CreditFixture.Balance.of(100));
    }

    private int charges() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_credit_charges", Integer.class);
    }

    @Test
    void theGlobalDailyCapStopsAllEleven() throws Exception {
        askAi(first).andExpect(status().isOk());
        int before = systemCount();
        setSystemCount(GLOBAL_PER_DAY);
        try {
            for (Persona persona : personas()) {
                int counted = counted(persona, "ACCOUNT");
                askAi(persona).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
                persona.call(get(USAGE)).andExpect(status().isOk()).andExpect(jsonPath("$.unlimited").value(true))
                    .andExpect(jsonPath("$.blockReason").value("AI_RATE_LIMIT"));
                assertThat(counted(persona, "ACCOUNT")).as(persona.key.name()).isEqualTo(counted);
            }
            assertThat(sent).hasSize(1);
        } finally {
            setSystemCount(before);
        }
    }

    /** From the next request on, and also for a request that had already passed the filter. */
    @ParameterizedTest
    @ValueSource(strings = {"ROLE", "IDENTITY", "BANNED"})
    void aFormerOwnerIsRefusedAsEveryPersona(String lost) throws Exception {
        for (Persona persona : personas()) {
            askAi(persona).andExpect(status().isOk());
        }
        List<SandboxPrincipal> running = personas().stream().map(persona -> principal(persona.key)).toList();
        switch (lost) {
            case "ROLE" -> jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", owner.id);
            case "BANNED" -> jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", owner.id);
            default -> jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?",
                "moved-" + UUID.randomUUID(), owner.id);
        }
        var before = financialRows();

        for (Persona persona : personas()) {
            for (var request : List.of(post("/api/ai/parse-diet"), get(USAGE))) {
                assertThat(persona.call(request).andReturn().getResponse().getStatus())
                    .as("%s %s", lost, persona.key).isIn(401, 403);
            }
        }
        for (SandboxPrincipal principal : running) {
            logIn(principal);
            String userId = principal.getUser().getUserId();
            assertThat(access.ownSandboxTrainer(userId) || access.ownSandboxMember(userId)).isFalse();
            assertThat(access.activeSandboxOwner()).isFalse();
            expectForbidden(() -> gate.admit(PaidAiRoute.PARSE_DIET, false));
            expectForbidden(() -> gate.reserveCall(PaidAiRoute.PARSE_DIET));
            expectForbidden(gate::usage);
        }
        assertThat(sent).hasSize(11);
        assertThat(financialRows()).as("Nothing was counted, held or sent").isEqualTo(before);
    }

    /** The exemption belongs to one account of one owner's current sandbox. Nothing about it can be borrowed. */
    @Test
    void theExemptionIsNotTransferredToAnyOtherAccountOrLogin() {
        String ownersLogin = socialAccounts.findByUserUserId(owner.id).getFirst().getId();
        for (Persona persona : personas()) {
            logIn(principal(persona.key));
            for (Persona asked : personas()) {
                boolean same = asked == persona;
                assertThat(access.ownSandboxTrainer(asked.id)).isEqualTo(same && asked == coach);
                assertThat(access.ownSandboxMember(asked.id)).isEqualTo(same && asked != coach);
            }
            for (Actor real : List.of(owner, trainer, member)) {
                expectNoExemption(real.id);
            }
            assertThat(access.outsideOwnSandbox(persona.id)).as("The trainer gate is still only the trainer's")
                .isEqualTo(persona != coach);

            var account = account(owner, persona.key);
            for (PrincipalDetails forged : List.of(new PrincipalDetails(account),
                new PrincipalDetails(account, null, ownersLogin), new SandboxPrincipal(account, otherMember.id),
                new SandboxPrincipal(account, null))) {
                logIn(forged);
                expectNoExemption(persona.id);
            }
        }
        for (Actor real : List.of(owner, trainer, member)) {
            for (String claimedOwner : List.of(owner.id, real.id)) {
                logIn(new SandboxPrincipal(users.findById(real.id).orElseThrow(), claimedOwner));
                expectNoExemption(real.id);
            }
        }
        SecurityContextHolder.clearContext();
        personas().forEach(persona -> expectNoExemption(persona.id));
    }

    /** A request from before the reset may finish, but only inside the standard limits. No trainer pays for it. */
    @Test
    void aRequestFromBeforeAResetLosesTheExemptionButKeepsItsOwnCounts() throws Exception {
        List<SandboxPrincipal> earlier = List.of(principal(SandboxPersona.TRAINER), principal(SandboxPersona.MEMBER_10));
        reset().andExpect(status().isOk());
        for (SandboxPrincipal principal : earlier) {
            logIn(principal);
            expectNoExemption(principal.getUser().getUserId());
            assertThat(gate.usage().quotaScope()).isEqualTo(QuotaScope.SANDBOX);
            assertThat(gate.admit(PaidAiRoute.PARSE_DIET, false).exempt()).isTrue();
            for (int call = 0; call < 10; call++) {
                gate.reserveCall(PaidAiRoute.PARSE_DIET);
            }
            assertThatThrownBy(() -> gate.reserveCall(PaidAiRoute.PARSE_DIET)).isInstanceOfSatisfying(
                PaidAiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        }
        SecurityContextHolder.clearContext();
        expectUsage(coach, "SANDBOX_TRAINER", "DIET", 10, 10, 10);
        expectUsage(members.getLast(), "SANDBOX_MEMBER", "DIET", 10, 10, 10);
        askAi(members.getLast()).andExpect(status().isOk());
    }

    private void expectNoExemption(String userId) {
        assertThat(access.ownSandboxTrainer(userId)).isFalse();
        assertThat(access.ownSandboxMember(userId)).isFalse();
    }

    private static void expectForbidden(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    /** What the filters give to a request that chose this persona. */
    private SandboxPrincipal principal(SandboxPersona key) {
        return new SandboxPrincipal(account(owner, key), owner.id);
    }

    private static void logIn(PrincipalDetails principal) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private void useEverything(Actor actor) {
        alreadyUsed(actor, "ACCOUNT", 100);
        alreadyUsed(actor, "FEATURE:DIET", 10);
    }

    private long reservations() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations", Long.class);
    }

    private int systemCount() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(reserved_calls), 0) FROM ai_request_limits"
            + " WHERE bucket_key = 'GLOBAL' AND usage_date = ?", Integer.class, today());
    }

    private void setSystemCount(int calls) {
        jdbc.update("UPDATE ai_request_limits SET reserved_calls = ? WHERE bucket_key = 'GLOBAL' AND usage_date = ?",
            calls, today());
    }
}
