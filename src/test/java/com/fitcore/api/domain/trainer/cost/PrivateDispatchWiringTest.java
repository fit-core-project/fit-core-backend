package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

/** 전체 앱의 Flyway, JPA 트랜잭션 관리자, 실제 시각으로 예약부터 확인까지 잇는다. 창구는 열지 않는다. */
@SpringBootTest
@ActiveProfiles("test")
class PrivateDispatchWiringTest {
    @Autowired
    private AiBudgetService budget;
    @Autowired
    private AiBudgetStore store;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private PrivateDispatchLifecycle lifecycle;

    @DynamicPropertySource
    static void openSyntheticCycle(DynamicPropertyRegistry registry) {
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(1));
        BudgetFixture.settings(
                "cycle.starts-at", start.toString(), "cycle.expires-at", start.plus(Duration.ofDays(30)).toString())
            .forEach((key, value) -> registry.add(AiBudgetConfig.PREFIX + key, () -> value));
    }

    @Test
    void costProtectionAloneDoesNotOpenTheListener() {
        assertThat(lifecycle.isAutoStartup()).isFalse();
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void realReservationIsClaimedOnceAndCommitted() {
        PrivateDispatchLedger ledger =
            new PrivateDispatchLedger(store, jdbc, transactionManager, Clock.systemUTC());
        BudgetHold hold = budget.reserve(UUID.randomUUID().toString(), "MEMBER", "DIET");
        long now = Instant.now().getEpochSecond();
        PrivateDispatchRequest unused = new PrivateDispatchRequest(false, now, PrivateDispatchFixture.nonce(),
            hold.reservationId(), null, null, 0, 0);
        PrivateDispatchRequest claim = new PrivateDispatchRequest(true, now, PrivateDispatchFixture.nonce(),
            hold.reservationId(), "DIET", hold.model(), hold.maxInput(), hold.maxOutput());

        assertThat(ledger.approve(unused)).isTrue();
        assertThat(ledger.approve(claim)).isTrue();
        assertThat(ledger.approve(claim)).isFalse();
        assertThat(ledger.approve(unused)).isFalse();

        budget.settle(hold.reservationId(), "UNUSED", null, null);
        assertThat(jdbc.queryForObject("SELECT status FROM ai_budget_reservations WHERE reservation_id = ?",
            String.class, hold.reservationId())).isEqualTo("UNKNOWN");
    }
}
