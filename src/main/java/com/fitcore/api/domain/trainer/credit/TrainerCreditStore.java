package com.fitcore.api.domain.trainer.credit;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditAccount;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditAdjustment;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeKind;

/**
 * 소유자 화면이 읽고 쓰는 V50 의 SQL. 이력은 추가만 한다.
 *
 * <p>계정과 조인해도 되는 이유: V50 의 FK 가 만들어졌다면 user_id 의 콜레이션이 서로 같다.
 *
 * <p>ownerId 는 언제나 지금 확인된 소유자의 ID 다. 역할만으로는 소유자인지 알 수 없으므로 부르는 쪽이 확인해서 넘긴다.
 */
@Component
@RequiredArgsConstructor
class TrainerCreditStore {
    /** 소유자는 역할이 ADMIN 인 채로 트레이너를 겸한다. 다른 ADMIN 은 트레이너가 아니다. 매개변수는 ownerId 하나다. */
    private static final String IS_TRAINER = "(p.account_role = 'TRAINER' OR p.user_id = ?)";
    /** 소유자 샌드박스의 합성 계정은 크레딧을 쓰지 않으므로 없는 계정이다. 트레이너였던 계정은 잔액 행이 있으면 나온다. */
    private static final String FROM_ACCOUNTS = " FROM user_profiles p"
        + " LEFT JOIN trainer_credit_accounts c ON c.trainer_id = p.user_id"
        + " WHERE p.is_deleted = 0 AND p.sandbox_owner_id IS NULL"
        + " AND (" + IS_TRAINER + " OR c.trainer_id IS NOT NULL)";
    /** 매개변수는 ownerId 두 번이다. */
    private static final String SELECT_ACCOUNTS = "SELECT p.user_id, p.nickname,"
        + " CASE WHEN " + IS_TRAINER + " AND p.status = 'ACTIVE' THEN 1 ELSE 0 END AS active_trainer,"
        + " COALESCE(c.available, 0) AS available, COALESCE(c.held, 0) AS held, COALESCE(c.spent, 0) AS spent"
        + FROM_ACCOUNTS;
    private static final String SELECT_ADJUSTMENTS = "SELECT adjustment_id, request_id, trainer_id, kind, amount,"
        + " available_after, reason, actor_id, created_at FROM trainer_credit_adjustments";

    private final JdbcTemplate jdbc;

    /** @param trainerId 누구의 잔액이었는지. 그 계정이 삭제됐으면 null */
    record StoredAdjustment(String trainerId, CreditAdjustment adjustment) {
    }

    List<CreditAccount> accounts(int limit, long offset, String ownerId) {
        return jdbc.query(SELECT_ACCOUNTS + " ORDER BY p.nickname, p.user_id LIMIT ? OFFSET ?",
            (rs, row) -> account(rs), ownerId, ownerId, limit, offset);
    }

    long countAccounts(String ownerId) {
        return count("SELECT COUNT(*)" + FROM_ACCOUNTS, ownerId);
    }

    Optional<CreditAccount> account(String trainerId, String ownerId) {
        return jdbc.query(SELECT_ACCOUNTS + " AND p.user_id = ?", (rs, row) -> account(rs), ownerId, ownerId, trainerId)
            .stream().findFirst();
    }

    /** 같은 트레이너의 지급과 회수를 한 줄로 세운다. 처음이면 0 인 잔액 행을 만든다. */
    void lock(String trainerId, LocalDateTime now) {
        String select = "SELECT trainer_id FROM trainer_credit_accounts WHERE trainer_id = ? FOR UPDATE";
        if (jdbc.queryForList(select, String.class, trainerId).isEmpty()) {
            // 동시에 처음 지급하면 한쪽은 다른 쪽이 만든 행을 기다린다.
            jdbc.update("INSERT INTO trainer_credit_accounts (trainer_id, available, held, spent, updated_at)"
                + " VALUES (?, 0, 0, 0, ?) ON DUPLICATE KEY UPDATE trainer_id = trainer_id", trainerId, now);
            jdbc.queryForObject(select, String.class, trainerId);
        }
    }

    /** lock 을 먼저 불러야 한다. */
    void grant(String trainerId, long amount, LocalDateTime now) {
        jdbc.update("UPDATE trainer_credit_accounts SET available = available + ?, updated_at = ? WHERE trainer_id = ?",
            amount, now, trainerId);
    }

    /** lock 을 먼저 불러야 한다. 쓸 수 있는 잔액보다 많으면 바꾸지 않고 false */
    boolean revoke(String trainerId, long amount, LocalDateTime now) {
        return jdbc.update("UPDATE trainer_credit_accounts SET available = available - ?, updated_at = ?"
            + " WHERE trainer_id = ? AND available >= ?", amount, now, trainerId, amount) == 1;
    }

    /** 바꾼 직후의 잔액을 함께 적는다. */
    void record(String requestId, String trainerId, String actorId, CreditChangeKind kind, long amount, String reason,
                LocalDateTime now) {
        jdbc.update("INSERT INTO trainer_credit_adjustments (request_id, trainer_id, actor_id, kind, amount,"
                + " available_after, reason, created_at)"
                + " SELECT ?, trainer_id, ?, ?, ?, available, ?, ? FROM trainer_credit_accounts WHERE trainer_id = ?",
            requestId, actorId, kind.name(), amount, reason, now, trainerId);
    }

    Optional<StoredAdjustment> adjustment(String requestId) {
        return jdbc.query(SELECT_ADJUSTMENTS + " WHERE request_id = ?",
            (rs, row) -> new StoredAdjustment(rs.getString("trainer_id"), adjustment(rs)), requestId)
            .stream().findFirst();
    }

    List<CreditAdjustment> history(String trainerId, int limit, long offset) {
        return jdbc.query(SELECT_ADJUSTMENTS + " WHERE trainer_id = ? ORDER BY adjustment_id DESC LIMIT ? OFFSET ?",
            (rs, row) -> adjustment(rs), trainerId, limit, offset);
    }

    long countHistory(String trainerId) {
        return count("SELECT COUNT(*) FROM trainer_credit_adjustments WHERE trainer_id = ?", trainerId);
    }

    private long count(String sql, Object... args) {
        Long count = jdbc.queryForObject(sql, Long.class, args);
        return count == null ? 0 : count;
    }

    private static CreditAccount account(ResultSet rs) throws SQLException {
        return new CreditAccount(rs.getString("user_id"), rs.getString("nickname"), rs.getInt("active_trainer") == 1,
            rs.getLong("available"), rs.getLong("held"), rs.getLong("spent"));
    }

    private static CreditAdjustment adjustment(ResultSet rs) throws SQLException {
        return new CreditAdjustment(Long.toString(rs.getLong("adjustment_id")), rs.getString("request_id"),
            CreditChangeKind.valueOf(rs.getString("kind")), rs.getLong("amount"), rs.getLong("available_after"),
            rs.getString("reason"), rs.getString("actor_id"),
            rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }
}
