package com.fitcore.api.domain.trainer.invitation;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountRole;

/**
 * V39 테이블의 SQL. 계정을 모두 잠근 다음 초대 행을 잠근다. 가입 트랜잭션은 MariaDB 기본값인 REPEATABLE READ 라서
 * 잠그지 않은 조회에는 예전 값이 보인다. 판단에는 lock 으로 읽은 값만 쓴다.
 */
@Component
@RequiredArgsConstructor
class InvitationStore {
    private static final String SELECT = "SELECT invitation_id, kind, actor_id, actor_epoch, qr_code, created_at,"
        + " expires_at, revoked_at, claimed_at, completed_at, user_id, user_epoch FROM invitations";
    private static final int LIST_LIMIT = 50;

    private final NamedParameterJdbcTemplate jdbc;

    /** @param sandbox 소유자 샌드박스의 합성 계정인지 */
    record Account(String userId, AccountRole role, boolean active, long epoch, boolean sandbox, String nickname) {
    }

    record Invitation(
        String id, InvitationKind kind, String actorId, long actorEpoch, String qrCode, LocalDateTime createdAt,
        LocalDateTime expiresAt, LocalDateTime revokedAt, LocalDateTime claimedAt, LocalDateTime completedAt,
        String userId, long userEpoch) {

        boolean expired(LocalDateTime now) {
            return expiresAt != null && !now.isBefore(expiresAt);
        }

        boolean claimedBy(String otherId) {
            return claimedAt != null && otherId.equals(userId);
        }
    }

    // ---- 계정 ----

    Optional<Account> account(String userId) {
        return account(userId, "");
    }

    /** 트랜잭션 안에서 호출해야 한다. */
    Optional<Account> lockAccount(String userId) {
        return account(userId, " FOR UPDATE");
    }

    private Optional<Account> account(String userId, String lock) {
        return jdbc.query("SELECT user_id, account_role, status, access_epoch, sandbox_owner_id, nickname"
                + " FROM user_profiles WHERE user_id = :userId AND is_deleted = 0" + lock,
            new MapSqlParameterSource("userId", userId),
            (rs, row) -> new Account(rs.getString("user_id"), AccountRole.valueOf(rs.getString("account_role")),
                "ACTIVE".equals(rs.getString("status")), rs.getLong("access_epoch"),
                rs.getString("sandbox_owner_id") != null, rs.getString("nickname"))).stream().findFirst();
    }

    // ---- 조회 ----

    Optional<Invitation> findByHash(String codeHash) {
        return one(SELECT + " WHERE code_hash = :value", codeHash);
    }

    Optional<Invitation> find(String id) {
        return one(SELECT + " WHERE invitation_id = :value", id);
    }

    Optional<Invitation> lock(String id) {
        return one(SELECT + " WHERE invitation_id = :value FOR UPDATE", id);
    }

    Optional<Invitation> openQr(String actorId) {
        return one(SELECT + " WHERE actor_id = :value AND open_qr = 1", actorId);
    }

    /** 일회용 초대만 최신순으로 */
    List<Invitation> listByActor(String actorId) {
        return list(SELECT + " WHERE actor_id = :value AND kind <> 'APPLICATION'"
            + " ORDER BY created_at DESC, invitation_id LIMIT " + LIST_LIMIT, actorId);
    }

    /** 이 사용자가 가입하면서 쓰고 아직 연결하지 않은 초대. 만료와 초대한 사람의 상태는 부르는 쪽이 확인한다. */
    List<Invitation> listReserved(String userId) {
        return list(SELECT + " WHERE user_id = :value AND completed_at IS NULL AND revoked_at IS NULL"
            + " ORDER BY created_at DESC, invitation_id LIMIT " + LIST_LIMIT, userId);
    }

    // ---- 변경 ----

    /** @param expiresAt QR 이면 null */
    void insert(String id, InvitationKind kind, Account actor, String code, LocalDateTime now, LocalDateTime expiresAt) {
        boolean qr = kind == InvitationKind.APPLICATION;
        jdbc.update("INSERT INTO invitations (invitation_id, kind, actor_id, actor_epoch, code_hash, qr_code, open_qr,"
                + " created_at, expires_at) VALUES (:id, :kind, :actorId, :epoch, :hash, :qrCode, :openQr, :now, :expiresAt)",
            new MapSqlParameterSource("id", id)
                .addValue("kind", kind.name())
                .addValue("actorId", actor.userId())
                .addValue("epoch", actor.epoch())
                .addValue("hash", InvitationCodes.hash(code))
                .addValue("qrCode", qr ? code : null, Types.CHAR)
                .addValue("openQr", qr ? 1 : null, Types.TINYINT)
                .addValue("now", now)
                .addValue("expiresAt", expiresAt, Types.TIMESTAMP));
    }

    void revoke(String id, LocalDateTime now) {
        jdbc.update("UPDATE invitations SET revoked_at = :now, open_qr = NULL"
                + " WHERE invitation_id = :id AND revoked_at IS NULL",
            new MapSqlParameterSource("id", id).addValue("now", now));
    }

    /** 가입한 사용자에게 묶어 둔다. 이 순간부터 다른 사람은 쓸 수 없다. */
    void reserve(String id, Account user, LocalDateTime now, LocalDateTime expiresAt) {
        use("UPDATE invitations SET claimed_at = :now, user_id = :userId, user_epoch = :epoch, expires_at = :expiresAt"
            + " WHERE invitation_id = :id AND claimed_at IS NULL AND revoked_at IS NULL",
            new MapSqlParameterSource("id", id).addValue("userId", user.userId()).addValue("epoch", user.epoch())
                .addValue("now", now).addValue("expiresAt", expiresAt));
    }

    void complete(String id, Account user, LocalDateTime now) {
        use("UPDATE invitations SET claimed_at = COALESCE(claimed_at, :now), completed_at = :now,"
            + " user_id = :userId, user_epoch = :epoch"
            + " WHERE invitation_id = :id AND completed_at IS NULL AND revoked_at IS NULL"
            + " AND (claimed_at IS NULL OR user_id = :userId)",
            new MapSqlParameterSource("id", id).addValue("userId", user.userId()).addValue("epoch", user.epoch())
                .addValue("now", now));
    }

    /** 잠그고 확인한 뒤라 늘 한 행이다. 아니면 이미 쓴 초대이므로 전체를 되돌린다. */
    private void use(String sql, MapSqlParameterSource params) {
        if (jdbc.update(sql, params) != 1) {
            throw InvitationException.invalid();
        }
    }

    private Optional<Invitation> one(String sql, String value) {
        return list(sql, value).stream().findFirst();
    }

    private List<Invitation> list(String sql, String value) {
        return jdbc.query(sql, new MapSqlParameterSource("value", value), (rs, row) -> invitation(rs));
    }

    private static Invitation invitation(ResultSet rs) throws SQLException {
        return new Invitation(rs.getString("invitation_id"), InvitationKind.valueOf(rs.getString("kind")),
            rs.getString("actor_id"), rs.getLong("actor_epoch"), rs.getString("qr_code"),
            time(rs, "created_at"), time(rs, "expires_at"), time(rs, "revoked_at"),
            time(rs, "claimed_at"), time(rs, "completed_at"),
            rs.getString("user_id"), rs.getLong("user_epoch"));
    }

    private static LocalDateTime time(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class);
    }
}
