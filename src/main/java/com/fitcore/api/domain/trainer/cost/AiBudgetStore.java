package com.fitcore.api.domain.trainer.cost;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.cost.BudgetPosition.PoolUse;
import com.fitcore.api.domain.trainer.cost.BudgetReservation.Outcome;
import com.fitcore.api.domain.trainer.cost.BudgetReservation.Status;

/** V22 테이블의 유일한 접근 경로. 쓰기는 모두 같은 트랜잭션에서 lock() 을 먼저 부른 뒤에만 한다. */
@Component
@RequiredArgsConstructor
class AiBudgetStore {
    private final JdbcTemplate jdbc;

    /** 모든 서버의 예약과 정산을 한 줄로 세운다. 잠금 행이 없으면 예외가 난다. */
    void lock() {
        jdbc.queryForObject("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE", Integer.class);
    }

    /** 잠그지 않고 잠금 행이 있는지만 본다. 없으면 모든 예약이 막힌 상태다. */
    boolean lockable() {
        return !jdbc.queryForList("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1", Integer.class).isEmpty();
    }

    List<BudgetCycle> cycles() {
        return jdbc.query("SELECT cycle_id, starts_at, expires_at, grant_micro, external_micro, qa_held_micro,"
                + " reserve_micro, member_limit_micro, trainer_limit_micro FROM ai_budget_cycles",
            (rs, row) -> new BudgetCycle(
                rs.getString("cycle_id"),
                instant(rs, "starts_at"),
                instant(rs, "expires_at"),
                rs.getLong("grant_micro"),
                rs.getLong("external_micro"),
                rs.getLong("qa_held_micro"),
                rs.getLong("reserve_micro"),
                rs.getLong("member_limit_micro"),
                rs.getLong("trainer_limit_micro")));
    }

    void insertCycle(BudgetCycle cycle, Instant now) {
        jdbc.update("INSERT INTO ai_budget_cycles (cycle_id, starts_at, expires_at, grant_micro, external_micro,"
                + " qa_held_micro, reserve_micro, member_limit_micro, trainer_limit_micro, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            cycle.id(), utc(cycle.startsAt()), utc(cycle.expiresAt()), cycle.grant(), cycle.external(),
            cycle.qaHeld(), cycle.reserve(), cycle.memberLimit(), cycle.trainerLimit(), utc(now));
    }

    /** 외부 사용분은 늘어나기만 한다. */
    void raiseExternal(BudgetCycle cycle) {
        jdbc.update("UPDATE ai_budget_cycles SET external_micro = ? WHERE cycle_id = ? AND external_micro < ?",
            cycle.external(), cycle.id(), cycle.external());
    }

    /** 정산과 미사용이 아닌 행은 모두 예약액 전체를 차감한다. */
    Map<BudgetPool, PoolUse> uses(String cycleId) {
        return jdbc.query("SELECT pool,"
                    + " SUM(CASE WHEN status = 'SETTLED' THEN charged_micro ELSE 0 END) AS committed_micro,"
                    + " SUM(CASE WHEN status IN ('SETTLED', 'UNUSED') THEN 0 ELSE reserved_micro END) AS held_micro"
                    + " FROM ai_budget_reservations WHERE cycle_id = ? GROUP BY pool",
                (rs, row) -> Map.entry(BudgetPool.valueOf(rs.getString("pool")),
                    new PoolUse(rs.getLong("committed_micro"), rs.getLong("held_micro"))),
                cycleId)
            .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** 주기를 가리지 않는다. */
    boolean requestUsed(String requestId) {
        return !jdbc.queryForList("SELECT reservation_id FROM ai_budget_reservations WHERE request_id = ?",
            String.class, requestId).isEmpty();
    }

    void insertHold(String reservationId, String requestId, String cycleId, BudgetPool pool, FeaturePlan plan,
                    Instant now) {
        jdbc.update("INSERT INTO ai_budget_reservations (reservation_id, request_id, cycle_id, pool, feature, model,"
                + " max_input, max_output, input_price_micro, output_price_micro, reserved_micro, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'HELD', ?)",
            reservationId, requestId, cycleId, pool.name(), plan.feature().name(), plan.model(),
            plan.maxInput(), plan.maxOutput(), plan.inputPrice(), plan.outputPrice(), plan.maxCost(), utc(now.truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
    }

    boolean dispatched(String reservationId) {
        return !jdbc.queryForList("SELECT reservation_id FROM ai_dispatch_claims WHERE reservation_id = ? FOR UPDATE",
            String.class, reservationId).isEmpty();
    }

    Optional<BudgetReservation> reservation(String reservationId) {
        return jdbc.query("SELECT max_input, max_output, input_price_micro, output_price_micro, status, charged_micro,"
                + " input_tokens, output_tokens FROM ai_budget_reservations WHERE reservation_id = ? FOR UPDATE",
            (rs, row) -> new BudgetReservation(
                rs.getInt("max_input"),
                rs.getInt("max_output"),
                rs.getLong("input_price_micro"),
                rs.getLong("output_price_micro"),
                new Outcome(Status.valueOf(rs.getString("status")), rs.getLong("charged_micro"),
                    rs.getObject("input_tokens", Integer.class), rs.getObject("output_tokens", Integer.class))),
            reservationId).stream().findFirst();
    }

    void close(String reservationId, Outcome outcome, Instant now) {
        jdbc.update("UPDATE ai_budget_reservations SET status = ?, charged_micro = ?, input_tokens = ?,"
                + " output_tokens = ?, closed_at = ? WHERE reservation_id = ?",
            outcome.status().name(), outcome.charged(), outcome.inputTokens(), outcome.outputTokens(), utc(now),
            reservationId);
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }
}
