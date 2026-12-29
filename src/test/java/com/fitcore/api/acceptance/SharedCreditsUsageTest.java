package com.fitcore.api.acceptance;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiUsage;
import com.fitcore.api.domain.trainer.paid.PaidAiUsage.QuotaScope;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.global.auth.PrincipalDetails;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Who is told the shared credit balance: only a real trainer, about their own. For everybody else the field is absent. */
class SharedCreditsUsageTest extends SandboxPaidSupport {
    private static final String FIELD = "sharedAvailableCredits";

    @Autowired TrainerCreditLedger ledger;
    @Autowired PaidAiGate gate;

    @Test
    void aRealTrainerSeesWhatIsLeftAfterGrantsHoldsAndTheirMembersCalls() throws Exception {
        connect(trainer, member);
        expectShared(trainer, 0);

        giveCredits(trainer, 100);
        giveCredits(otherTrainer, 7);
        expectShared(trainer, 100);
        expectShared(otherTrainer, 7);

        String returned = hold();
        expectShared(trainer, 80);
        ledger.close(returned, false, Instant.now());
        expectShared(trainer, 100);

        String used = hold();
        expectShared(trainer, 80);
        ledger.close(used, true, Instant.now());
        expectShared(trainer, 80);

        askAi(member).andExpect(status().isOk());
        expectShared(trainer, 60);
        expectShared(otherTrainer, 7);
    }

    /** Each of them has a balance of their own or shares one, so only the role keeps the number away. */
    @Test
    void nobodyElseGetsTheFieldAtAll() throws Exception {
        connect(trainer, member);
        giveCredits(trainer, 100);
        giveCredits(otherTrainer, 100);
        for (Actor funded : List.of(owner, member, otherMember, coach)) {
            CreditFixture.fund(jdbc, funded.id, 100);
        }

        List<Actor> others = new ArrayList<>(List.of(owner, member, otherMember));
        others.addAll(personas());
        // An older token does not say which social login it came from, so it is not a verified owner either.
        others.add(new Actor(users.findById(owner.id).orElseThrow(), null));
        for (Actor other : others) {
            expectAbsent(other);
        }

        owner.call(submit("/api/admin/accounts/" + otherMember.id + "/role",
            json.createObjectNode().put("role", "ADMIN"))).andExpect(status().isNoContent());
        Actor delegate = new Actor(users.findById(otherMember.id).orElseThrow(),
            socialAccounts.findByUserUserId(otherMember.id).getFirst().getId());
        delegate.call(get("/api/admin/audit-logs")).andExpect(status().isOk());
        expectAbsent(delegate);

        // The balance row outlives the role.
        for (String role : List.of("MEMBER", "ADMIN")) {
            jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, otherTrainer.id);
            expectAbsent(otherTrainer);
        }
    }

    /** The filters refuse this login. The gate must not show the number even if one of them let it through. */
    @Test
    void anOrdinaryLoginOfTheSyntheticTrainerIsNotARealTrainer() {
        CreditFixture.fund(jdbc, coach.id, 100);
        var login = new PrincipalDetails(account(owner, SandboxPersona.TRAINER));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(login, null, login.getAuthorities()));
        try {
            PaidAiUsage usage = gate.usage();
            assertThat(usage.quotaScope()).isEqualTo(QuotaScope.ACCOUNT);
            assertThat(usage.sharedAvailableCredits()).isNull();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** A diet call costs 20. */
    private String hold() {
        String reservation = UUID.randomUUID().toString();
        assertThat(ledger.hold(reservation, trainer.id, "DIET", Instant.now())).isTrue();
        return reservation;
    }

    /** Looking changes nothing, and the balance is the only thing added to the response. */
    private void expectShared(Actor actor, long credits) throws Exception {
        var before = financialRows();
        JsonNode usage = usage(actor);
        assertThat(financialRows()).isEqualTo(before);
        assertThat(usage.required(FIELD).isIntegralNumber()).isTrue();
        assertThat(usage.required(FIELD).asLong()).isEqualTo(credits);
        assertThat(usage.fieldNames()).toIterable().containsExactlyInAnyOrder("approved", "enabled", "dayKst", "limits",
            "blockReason", "unlimited", "quotaScope", FIELD);
    }

    private void expectAbsent(Actor actor) throws Exception {
        assertThat(usage(actor).has(FIELD)).as(actor.id).isFalse();
    }

    private JsonNode usage(Actor actor) throws Exception {
        return body(actor.call(get(USAGE)).andExpect(status().isOk()));
    }
}
