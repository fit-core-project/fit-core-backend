package com.fitcore.api.acceptance;

import java.util.List;

import com.fitcore.api.domain.trainer.credit.CreditFixture;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** One diet call reserves exactly this cent, so after any settled call the shared money limit refuses the next one. */
@TestPropertySource(properties = "fit.trainer.cost.cycle.member-limit-usd=0.01")
class OwnerSandboxBudgetTest extends SandboxPaidSupport {

    @Test
    void neitherAnotherPersonaNorAResetNorCreditsGetAroundTheSharedMoneyLimit() throws Exception {
        connect(trainer, member);
        giveCredits(trainer, 1000);
        askAi(first).andExpect(status().isOk());
        List<Actor> everyone = List.of(second, coach, first, owner, member);
        for (Actor actor : everyone) {
            expectNoMoneyLeft(actor);
        }
        var before = financialRows();
        reset().andExpect(status().isOk());
        assertThat(financialRows()).isEqualTo(before);
        for (Actor actor : everyone) {
            expectNoMoneyLeft(actor);
        }
        assertThat(sent).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(charged_micro), 0) FROM ai_budget_reservations",
            Long.class)).isEqualTo(110L);
        assertThat(CreditFixture.balance(jdbc, trainer.id)).as("A call refused for money costs no credits")
            .isEqualTo(CreditFixture.Balance.of(1000));
    }

    private void expectNoMoneyLeft(Actor actor) throws Exception {
        askAi(actor).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AI_PAID_UNAVAILABLE"));
    }
}
