package com.fitcore.api.acceptance;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fitcore.api.domain.trainer.cost.AiBudgetException;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Isolated H2 cycle. One member reservation consumes exactly the last cent. No model calls. */
@TestPropertySource(properties = {
    "spring.datasource.url=jdbc:h2:mem:costBoundary;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
    "fit.trainer.cost.enabled=true", "fit.trainer.cost.evidence.cycle=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.evidence.paid-disabled=true", "fit.trainer.cost.cycle.id=synthetic-boundary",
    "fit.trainer.cost.cycle.grant-usd=53", "fit.trainer.cost.cycle.external-usd=0",
    "fit.trainer.cost.cycle.qa-held-usd=15", "fit.trainer.cost.cycle.reserve-usd=5.30",
    "fit.trainer.cost.cycle.member-limit-usd=0.01", "fit.trainer.cost.cycle.trainer-limit-usd=4.67",
    "fit.trainer.cost.features.diet.model=synthetic", "fit.trainer.cost.features.diet.max-input=500",
    "fit.trainer.cost.features.diet.max-output=500", "fit.trainer.cost.features.diet.input-usd-per-million=10",
    "fit.trainer.cost.features.diet.output-usd-per-million=10"
})
class BudgetBoundaryAcceptanceTest extends TrainerApprovalSupport {
    @Autowired AiBudgetService ledger;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void cycle(DynamicPropertyRegistry properties) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        properties.add("fit.trainer.cost.cycle.starts-at", () -> now.minusSeconds(3600).toString());
        properties.add("fit.trainer.cost.cycle.expires-at", () -> now.plusSeconds(3600).toString());
    }

    @Test
    void onlyTheVerifiedOwnerCanReadBudgetStatus() throws Exception {
        for (Actor other : List.of(member, trainer)) {
            other.call(get("/api/admin/ai-budget")).andExpect(status().isForbidden());
        }
        owner.call(get("/api/admin/ai-budget")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.cycleId").value("synthetic-boundary"))
            .andExpect(jsonPath("$.qaHeldUsd").value("15.00"));
    }

    @Test
    void oneLastCentAllowsOnlyOneReservationAndOneDispatchEvenIfUsageIsLost() throws Exception {
        race(() -> {
            try {
                ledger.reserve(UUID.randomUUID().toString(), "MEMBER", "DIET");
                return true;
            } catch (AiBudgetException e) {
                assertThat(e.getMessage()).isEqualTo("POOL_LIMIT");
                return false;
            }
        });
        String id = jdbc.queryForObject("SELECT reservation_id FROM ai_budget_reservations"
            + " WHERE status = 'HELD' AND reserved_micro = 10000 AND pool = 'MEMBER'", String.class);
        race(() -> {
            try {
                return jdbc.update("INSERT INTO ai_dispatch_claims (reservation_id) VALUES (?)", id) == 1;
            } catch (DuplicateKeyException duplicate) {
                return false;
            }
        });
        // An early-return receipt cannot release a hold once the AI worker has claimed it.
        ledger.settle(id, "UNUSED", null, null);
        assertThat(jdbc.queryForObject("SELECT status FROM ai_budget_reservations WHERE reservation_id = ?",
            String.class, id)).isEqualTo("UNKNOWN");
        assertThatThrownBy(() -> ledger.reserve(UUID.randomUUID().toString(), "MEMBER", "DIET"))
            .isInstanceOf(AiBudgetException.class).hasMessage("POOL_LIMIT");
    }

    private static void race(Callable<Boolean> action) throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> request = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return action.call();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(request);
            var b = pool.submit(request);
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(true, false);
        }
    }
}
