package com.fitcore.api.domain.trainer.cost;

import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.NOW;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.RESERVATION;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.ascii;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;

/** V22, V23 을 적용한 빈 H2 에서 실제 커밋과 잠금으로 확인한다. */
class PrivateDispatchLedgerTest {
    private static final String HELD = "HELD:307200:0";

    private PrivateDispatchFixture db;

    @BeforeEach
    void open() throws SQLException {
        db = new PrivateDispatchFixture();
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void exactReservationIsClaimedOnceWithoutTouchingTheMoney() {
        assertThat(claim(RESERVATION)).isTrue();
        assertThat(db.claims()).isEqualTo(1);
        assertThat(claim(RESERVATION)).isFalse();
        assertThat(claim(UUID.randomUUID().toString())).isFalse();

        assertThat(db.claims()).isEqualTo(1);
        assertThat(db.money(RESERVATION)).isEqualTo(HELD);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ai_budget_reservations SET status = 'SETTLED'", "ai_budget_reservations SET status = 'UNUSED'",
        "ai_budget_reservations SET status = 'UNKNOWN'", "ai_budget_reservations SET pool = 'TRAINER'",
        "ai_budget_reservations SET feature = 'ROUTINE'", "ai_budget_reservations SET feature = 'diet'",
        "ai_budget_reservations SET model = 'gpt-5.4-mini'", "ai_budget_reservations SET model = 'GPT-5.4'",
        "ai_budget_reservations SET model = 'gpt-5.4 '",
        "ai_budget_reservations SET max_input = 98303", "ai_budget_reservations SET max_input = 98305",
        "ai_budget_reservations SET max_output = 4095", "ai_budget_reservations SET max_output = 4097",
        "ai_budget_reservations SET input_price_micro = 0", "ai_budget_reservations SET output_price_micro = 0",
        "ai_budget_reservations SET input_price_micro = -1", "ai_budget_reservations SET output_price_micro = -1",
        "ai_budget_reservations SET reserved_micro = 307199",
        "ai_budget_reservations SET created_at = TIMESTAMP '2027-01-15 07:58:59.999999'",
        "ai_budget_reservations SET created_at = TIMESTAMP '2027-01-15 08:00:00.000001'",
        "ai_budget_cycles SET expires_at = TIMESTAMP '2027-01-15 08:00:00'",
        "ai_budget_cycles SET starts_at = TIMESTAMP '2027-01-15 08:00:01'"
    })
    void anyMismatchIsRefused(String change) {
        db.jdbc.update("UPDATE " + change);

        assertThat(claim(RESERVATION)).isFalse();
        assertThat(db.claims()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ai_budget_reservations SET created_at = TIMESTAMP '2027-01-15 07:59:00'",
        "ai_budget_reservations SET reserved_micro = 307201",
        "ai_budget_cycles SET expires_at = TIMESTAMP '2027-01-15 08:00:01'",
        "ai_budget_cycles SET starts_at = TIMESTAMP '2027-01-15 08:00:00'"
    })
    void valuesExactlyOnTheBoundaryAreAccepted(String change) {
        db.jdbc.update("UPDATE " + change);

        assertThat(claim(RESERVATION)).isTrue();
    }

    /** MariaDB 처럼 대소문자를 구분하지 않는 열에서도 글자가 정확히 같아야 한다. */
    @ParameterizedTest
    @CsvSource({"model, GPT-5.4", "feature, diet"})
    void caseIsComparedExactlyEvenWhenTheColumnIgnoresIt(String column, String stored) throws SQLException {
        db.alter("ALTER TABLE ai_budget_reservations ALTER COLUMN " + column
            + " SET DATA TYPE VARCHAR_IGNORECASE(80)");
        assertThat(claim(RESERVATION)).isTrue();
        String other = UUID.randomUUID().toString();
        db.hold(other);
        db.jdbc.update("UPDATE ai_budget_reservations SET " + column + " = ? WHERE reservation_id = ?", stored, other);
        // SQL 비교만으로는 두 행이 모두 맞는다.
        assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations"
            + " WHERE feature = 'DIET' AND model = 'gpt-5.4'", Integer.class)).isEqualTo(2);

        assertThat(claim(other)).isFalse();
        assertThat(db.claims()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- UNUSED 와 정산

    @Test
    void unusedOnlyConfirmsAnOpenHoldThatWasNeverDispatched() {
        assertThat(unused(RESERVATION)).isTrue();
        assertThat(unused(RESERVATION)).isTrue();
        assertThat(unused(UUID.randomUUID().toString())).isFalse();
        assertThat(db.money(RESERVATION)).isEqualTo(HELD);
        assertThat(db.claims()).isZero();

        assertThat(claim(RESERVATION)).isTrue();
        assertThat(unused(RESERVATION)).isFalse();
        assertThat(db.money(RESERVATION)).isEqualTo(HELD);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SETTLED", "UNUSED", "UNKNOWN"})
    void closedReservationCannotBeConfirmedUnused(String status) {
        db.jdbc.update("UPDATE ai_budget_reservations SET status = ?", status);

        assertThat(unused(RESERVATION)).isFalse();
    }

    @Test
    void settlementAndClaimAgreeInEitherOrder() {
        String released = UUID.randomUUID().toString();
        db.hold(released);

        assertThat(claim(RESERVATION)).isTrue();
        db.settlement().settle(RESERVATION, "UNUSED", null, null);
        assertThat(db.money(RESERVATION)).startsWith("UNKNOWN:307200:");

        db.settlement().settle(released, "UNUSED", null, null);
        assertThat(claim(released)).isFalse();
        assertThat(db.claims()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 잠금

    @Test
    void missingLockRowRefusesEverything() {
        db.jdbc.update("DELETE FROM ai_budget_lock");

        assertThatThrownBy(() -> claim(RESERVATION)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> unused(RESERVATION)).isInstanceOf(DataAccessException.class);
        assertThat(db.claims()).isZero();
    }

    @Test
    void timeIsCheckedAgainAfterWaitingForTheLock() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection blocker = db.dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE").next();
            Future<Boolean> waiting = executor.submit(() -> claim(RESERVATION));
            Thread.sleep(300);
            assertThat(waiting.isDone()).isFalse();

            // 예약(60초)은 아직 쓸 수 있지만 요청(30초)은 이미 오래됐다.
            db.clock.set(NOW.plusSeconds(31));
            blocker.commit();

            assertThat(waiting.get(20, TimeUnit.SECONDS)).isFalse();
            assertThat(db.claims()).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    /** 서버 두 대를 흉내 낸다. */
    @Test
    void simultaneousClaimsSucceedOnce() throws Exception {
        List<PrivateDispatchLedger> servers = List.of(db.ledger(), db.ledger());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(12);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                PrivateDispatchLedger server = servers.get(i % 2);
                PrivateDispatchRequest request = parse(PrivateDispatchFixture.claim(RESERVATION));
                results.add(executor.submit(() -> {
                    start.await();
                    return server.approve(request);
                }));
            }
            start.countDown();
            int approved = 0;
            for (Future<Boolean> result : results) {
                approved += result.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(approved).isEqualTo(1);
            assertThat(db.claims()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- helpers

    private boolean claim(String reservationId) {
        return db.ledger().approve(parse(PrivateDispatchFixture.claim(reservationId)));
    }

    private boolean unused(String reservationId) {
        return db.ledger().approve(parse(PrivateDispatchFixture.unused(reservationId)));
    }

    private static PrivateDispatchRequest parse(String body) {
        return PrivateDispatchRequest.parse(ascii(body)).orElseThrow();
    }
}
