package com.fitcore.api.acceptance;

import java.util.List;

import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real sign-in, limiter, gate and ledgers. Only the verified owner has no individual limit. SandboxQuotaTest has the personas. */
@TestPropertySource(properties = {"ai.limits.user-per-minute=2",
    "fit.trainer.cost.features.routine.model=synthetic", "fit.trainer.cost.features.routine.max-input=500",
    "fit.trainer.cost.features.routine.max-output=500", "fit.trainer.cost.features.routine.input-usd-per-million=10",
    "fit.trainer.cost.features.routine.output-usd-per-million=10"})
class OwnerQuotaTest extends SandboxPaidSupport {
    private static final int GLOBAL_PER_DAY = 10_000;

    /** The report behind this fix: the owner had used 5 of 5 routines today. */
    @Test
    void anOwnerWhoAlreadyUsedEverythingTodayCanCallAtOnceAndTheOldCountsStay() throws Exception {
        useEverything(owner);
        expectUsage(owner, "MASTER", "ROUTINE", 5, 5, 5);
        owner.call(get(USAGE)).andExpect(jsonPath("$.blockReason").isEmpty())
            .andExpect(jsonPath("$.approved").value(true)).andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.limits.length()").value(5));

        long held = reservations();
        owner.call(post("/api/routines/generate").contentType(MediaType.APPLICATION_JSON).content("""
            {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal",
             "timeAvailableMin":30,"goal":"strength"}
            """)).andExpect(status().isOk());
        // Two calls a minute is the individual limit here, so these also pass that limiter.
        for (int call = 0; call < 3; call++) {
            askAi(owner).andExpect(status().isOk());
        }

        assertThat(sent).hasSize(4).first().asString().endsWith("/generate-routine");
        assertThat(counted(owner, "FEATURE:ROUTINE")).isEqualTo(6);
        assertThat(counted(owner, "FEATURE:DIET")).isEqualTo(13);
        assertThat(counted(owner, "ACCOUNT")).isEqualTo(104);
        assertThat(reservations()).as("Every call still reserves money").isEqualTo(held + 4);
        expectUsage(owner, "MASTER", "ROUTINE", 5, 6, 5);
    }

    /** Without the exemption there is no trainer to pay for the same person either, so nothing is called or counted. */
    @ParameterizedTest
    @ValueSource(strings = {"TOKEN", "ROLE", "IDENTITY"})
    void theSamePersonIsOrdinaryUnlessThisLoginIsTheVerifiedOwner(String missing) throws Exception {
        useEverything(owner);
        askAi(owner).andExpect(status().isOk());
        Actor downgraded = switch (missing) {
            // An older token does not say which social login it came from.
            case "TOKEN" -> new Actor(users.findById(owner.id).orElseThrow(), null);
            case "ROLE" -> {
                jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", owner.id);
                yield owner;
            }
            default -> {
                jdbc.update("UPDATE social_accounts SET provider_id = CONCAT('moved-', id) WHERE user_id = ?", owner.id);
                yield owner;
            }
        };

        expectNobodyPays(downgraded);
        assertThat(counted(downgraded, "FEATURE:DIET")).isEqualTo(11);
    }

    /** A former owner who is now somebody's member is that trainer's ordinary member. The earlier calls still count. */
    @Test
    void aFormerOwnerWithATrainerGetsTheOrdinaryLimits() throws Exception {
        useEverything(owner);
        giveCredits(trainer, 100);
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", owner.id);
        connect(trainer, owner);

        expectNoNumbers(owner, "AI_RATE_LIMIT");
        askAi(owner).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
        assertThat(sent).isEmpty();
        assertThat(counted(owner, "FEATURE:DIET")).isEqualTo(10);
        assertThat(CreditFixture.balance(jdbc, trainer.id)).isEqualTo(CreditFixture.Balance.of(100));
    }

    @Test
    void realAccountsAlsoGetTheOrdinaryPerMinuteLimit() throws Exception {
        connect(trainer, member);
        giveCredits(trainer, 100);
        for (Actor ordinary : List.of(trainer, member)) {
            askAi(ordinary).andExpect(status().isOk());
            askAi(ordinary).andExpect(status().isOk());
            askAi(ordinary).andExpect(status().isTooManyRequests());
            assertThat(counted(ordinary, "FEATURE:DIET")).as("The third call never reached the ledger").isEqualTo(2);
        }
        askAi(owner).andExpect(status().isOk());
        askAi(second).andExpect(status().isOk());
    }

    /** A delegated admin is neither the owner nor anybody's trainer or member. */
    @Test
    void aDelegatedAdminHasNoExemptionAndNobodyToPay() throws Exception {
        owner.call(submit("/api/admin/accounts/" + otherMember.id + "/role",
            json.createObjectNode().put("role", "ADMIN"))).andExpect(status().isNoContent());
        var login = socialAccounts.findByUserUserId(otherMember.id).getFirst();
        Actor delegate = new Actor(users.findById(otherMember.id).orElseThrow(), login.getId());
        delegate.call(get("/api/admin/audit-logs")).andExpect(status().isOk());

        expectNobodyPays(delegate);
        withHeader(delegate, SandboxPersona.MEMBER_1.name(), get(USAGE)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
    }

    @Test
    void theGlobalDailyCapStopsTheOwnerToo() throws Exception {
        askAi(owner).andExpect(status().isOk());
        String global = "UPDATE ai_request_limits SET reserved_calls = ? WHERE bucket_key = 'GLOBAL' AND usage_date = ?";
        int before = jdbc.queryForObject("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = 'GLOBAL'"
            + " AND usage_date = ?", Integer.class, today());
        jdbc.update(global, GLOBAL_PER_DAY, today());
        try {
            askAi(owner).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
            owner.call(get(USAGE)).andExpect(status().isOk()).andExpect(jsonPath("$.unlimited").value(true))
                .andExpect(jsonPath("$.blockReason").value("AI_RATE_LIMIT"));
            assertThat(sent).hasSize(1);
            assertThat(counted(owner, "FEATURE:DIET")).isEqualTo(1);
        } finally {
            jdbc.update(global, before, today());
        }
    }

    private void useEverything(Actor actor) {
        alreadyUsed(actor, "ACCOUNT", 100);
        alreadyUsed(actor, "FEATURE:ROUTINE", 5);
        alreadyUsed(actor, "FEATURE:DIET", 10);
    }

    private long reservations() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations", Long.class);
    }
}
