package com.fitcore.api.domain.trainer.cost;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 예약 하나를 한 번만 쓰게 한다. 예약·정산과 같은 잠금을 먼저 얻고, 금액과 상태는 바꾸지 않는다. */
final class PrivateDispatchLedger {
    static final Duration MAX_HOLD_AGE = Duration.ofSeconds(60);
    static final int TIMEOUT_SECONDS = 5;

    private static final String CLAIM = "INSERT INTO ai_dispatch_claims (reservation_id)"
        + " SELECT r.reservation_id FROM ai_budget_reservations r"
        + " JOIN ai_budget_cycles c ON c.cycle_id = r.cycle_id"
        + " LEFT JOIN ai_dispatch_claims d ON d.reservation_id = r.reservation_id"
        + " WHERE r.reservation_id = ? AND r.status = 'HELD' AND r.pool = 'MEMBER'"
        + " AND r.feature = ? AND r.model = ? AND r.max_input = ? AND r.max_output = ?"
        + " AND r.created_at BETWEEN ? AND ? AND r.created_at >= c.starts_at AND c.expires_at > ?"
        + " AND r.input_price_micro > 0 AND r.output_price_micro > 0"
        + " AND r.reserved_micro * 1000000"
        + " >= r.max_input * r.input_price_micro + r.max_output * r.output_price_micro"
        + " AND d.reservation_id IS NULL";

    private static final String UNUSED = "SELECT r.reservation_id FROM ai_budget_reservations r"
        + " LEFT JOIN ai_dispatch_claims d ON d.reservation_id = r.reservation_id"
        + " WHERE r.reservation_id = ? AND r.status = 'HELD' AND d.reservation_id IS NULL";

    private final AiBudgetStore store;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;

    PrivateDispatchLedger(AiBudgetStore store, JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                          Clock clock) {
        this.store = store;
        this.jdbc = jdbc;
        this.clock = clock;
        // 전용 스레드에는 바깥 트랜잭션이 없으므로 기본값(REQUIRED)으로도 execute 가 끝나면 커밋된 뒤다.
        this.transaction = new TransactionTemplate(transactionManager);
        // 잠금을 기다린 뒤 최신 상태를 읽는다. AiBudgetService 와 같은 이유다.
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(TIMEOUT_SECONDS);
    }

    /** 커밋까지 끝났을 때만 true. 저장소 오류는 예외로 나가고 부르는 쪽이 거절한다. */
    boolean approve(PrivateDispatchRequest request) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            store.lock();
            // 잠금을 기다리는 사이 AI 서버가 포기했을 수 있어 시각을 다시 본다.
            Instant now = clock.instant();
            return request.freshAt(now)
                && (request.claim() ? claim(request, now) : unused(request.reservationId()));
        }));
    }

    private boolean claim(PrivateDispatchRequest request, Instant now) {
        LocalDateTime until = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        return sameText(request) && jdbc.update(CLAIM, request.reservationId(), request.feature(), request.model(),
            request.maxInput(), request.maxOutput(), until.minus(MAX_HOLD_AGE), until, until) == 1;
    }

    /** MariaDB 기본 정렬은 대소문자와 끝 공백을 구분하지 않으므로 저장된 글자를 여기서 그대로 비교한다. */
    private boolean sameText(PrivateDispatchRequest request) {
        List<Boolean> same = jdbc.query(
            "SELECT reservation_id, feature, model FROM ai_budget_reservations WHERE reservation_id = ?",
            (rs, row) -> request.reservationId().equals(rs.getString("reservation_id"))
                && request.feature().equals(rs.getString("feature"))
                && request.model().equals(rs.getString("model")),
            request.reservationId());
        return same.equals(List.of(true));
    }

    /** 호출하지 않았다는 확인만 한다. 예약을 푸는 일은 정산이 맡는다. */
    private boolean unused(String reservationId) {
        return jdbc.queryForList(UNUSED, String.class, reservationId).size() == 1;
    }
}
