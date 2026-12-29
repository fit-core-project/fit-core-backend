package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.DelegationViews.AuditView;
import com.fitcore.api.domain.trainer.account.DelegationViews.DelegationAction;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;
import com.fitcore.api.domain.trainer.account.DelegationViews.ViewMode;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/** V41 표의 SQL. 시각은 UTC 로 저장한다. 쓰기는 사용자 행 → 초대 → MFA 순서로 잠근 트랜잭션 안에서 부른다. */
@Component
@RequiredArgsConstructor
class DelegationStore {
    /** 로그인 세션은 길어야 30일이라 그보다 오래된 로그인의 상태는 쓸 일이 없다. */
    private static final Duration LOGIN_STATE_KEPT = Duration.ofDays(31);
    private static final String SELECT_GRANTS =
        "SELECT grant_id, user_id, grant_type, granted_by, access_epoch, granted_at FROM delegation_grants";
    private static final String SELECT_INVITES =
        "SELECT invite_id, email_mac, masked_email, grant_type, invited_by, created_at, expires_at,"
            + " signed_up_at, signup_user_id FROM delegation_invites";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param signedUpAt 이 초대로 가입한 시각. 가입에 쓰지 않았으면 null
     * @param signupUserId 이 초대로 가입한 사용자. 그 계정이 지워졌으면 signedUpAt 이 있어도 null
     */
    record Invite(
        String inviteId, String emailMac, String maskedEmail, GrantType grantType, String invitedBy,
        Instant createdAt, Instant expiresAt, Instant signedUpAt, String signupUserId) {
    }

    record Grant(
        String grantId, String userId, GrantType grantType, String grantedBy, long epoch, Instant grantedAt) {
    }

    record Mfa(String sealedSecret, boolean confirmed, long lastStep, int failedAttempts, Instant lockedUntil) {
    }

    // ---------------------------------------------------------------- 초대

    void insertInvite(Invite invite, String tokenHash) {
        jdbc.update("INSERT INTO delegation_invites"
                + " (invite_id, token_hash, email_mac, masked_email, grant_type, invited_by, created_at, expires_at)"
                + " VALUES (:id, :hash, :mac, :masked, :type, :by, :createdAt, :expiresAt)",
            new MapSqlParameterSource("id", invite.inviteId())
                .addValue("hash", tokenHash)
                .addValue("mac", invite.emailMac())
                .addValue("masked", invite.maskedEmail())
                .addValue("type", invite.grantType().name())
                .addValue("by", invite.invitedBy())
                .addValue("createdAt", utc(invite.createdAt()))
                .addValue("expiresAt", utc(invite.expiresAt())));
    }

    List<Invite> invites() {
        return jdbc.query(SELECT_INVITES + " ORDER BY created_at DESC, invite_id", DelegationStore::toInvite);
    }

    Optional<Invite> findInvite(String tokenHash) {
        return first(SELECT_INVITES + " WHERE token_hash = :hash", new MapSqlParameterSource("hash", tokenHash));
    }

    Optional<Invite> lockInvite(String tokenHash) {
        return PtSessionLocks.acquire(() -> first(SELECT_INVITES + " WHERE token_hash = :hash FOR UPDATE",
            new MapSqlParameterSource("hash", tokenHash)));
    }

    Optional<Invite> lockInviteById(String inviteId) {
        return PtSessionLocks.acquire(() -> first(SELECT_INVITES + " WHERE invite_id = :id FOR UPDATE",
            new MapSqlParameterSource("id", inviteId)));
    }

    Optional<Invite> lockInviteFor(String emailMac, GrantType type) {
        return PtSessionLocks.acquire(() -> first(
            SELECT_INVITES + " WHERE email_mac = :mac AND grant_type = :type FOR UPDATE",
            new MapSqlParameterSource("mac", emailMac).addValue("type", type.name())));
    }

    /** 잠근 초대여야 한다. */
    void recordSignup(String inviteId, String userId, Instant now) {
        jdbc.update("UPDATE delegation_invites SET signed_up_at = :now, signup_user_id = :userId WHERE invite_id = :id",
            new MapSqlParameterSource("id", inviteId).addValue("userId", userId).addValue("now", utc(now)));
    }

    void deleteInvite(String inviteId) {
        jdbc.update("DELETE FROM delegation_invites WHERE invite_id = :id", new MapSqlParameterSource("id", inviteId));
    }

    // ---------------------------------------------------------------- 권한

    List<Grant> grants() {
        return jdbc.query(SELECT_GRANTS + " ORDER BY granted_at DESC, grant_id", DelegationStore::toGrant);
    }

    List<Grant> grantsOf(String userId) {
        return jdbc.query(SELECT_GRANTS + " WHERE user_id = :userId",
            new MapSqlParameterSource("userId", userId), DelegationStore::toGrant);
    }

    Optional<Grant> findGrant(String grantId) {
        return jdbc.query(SELECT_GRANTS + " WHERE grant_id = :id",
            new MapSqlParameterSource("id", grantId), DelegationStore::toGrant).stream().findFirst();
    }

    /** 같은 종류의 예전 권한은 끝난 것까지 이 권한으로 바꾼다. */
    void replaceGrant(Grant grant) {
        MapSqlParameterSource params = new MapSqlParameterSource("id", grant.grantId())
            .addValue("userId", grant.userId())
            .addValue("type", grant.grantType().name())
            .addValue("by", grant.grantedBy())
            .addValue("epoch", grant.epoch())
            .addValue("at", utc(grant.grantedAt()));
        jdbc.update("DELETE FROM delegation_grants WHERE user_id = :userId AND grant_type = :type", params);
        jdbc.update("INSERT INTO delegation_grants (grant_id, user_id, grant_type, granted_by, access_epoch, granted_at)"
            + " VALUES (:id, :userId, :type, :by, :epoch, :at)", params);
    }

    boolean deleteGrant(String grantId) {
        return jdbc.update("DELETE FROM delegation_grants WHERE grant_id = :id",
            new MapSqlParameterSource("id", grantId)) == 1;
    }

    // ---------------------------------------------------------------- MFA

    Optional<Mfa> findMfa(String userId) {
        return jdbc.query("SELECT sealed_secret, confirmed_at, last_step, failed_attempts, locked_until"
                + " FROM delegation_mfa WHERE user_id = :userId",
            new MapSqlParameterSource("userId", userId),
            (rs, row) -> new Mfa(rs.getString("sealed_secret"), instant(rs, "confirmed_at") != null,
                rs.getLong("last_step"), rs.getInt("failed_attempts"), instant(rs, "locked_until")))
            .stream().findFirst();
    }

    void startMfa(String userId, String sealedSecret) {
        deleteMfa(userId);
        jdbc.update("INSERT INTO delegation_mfa (user_id, sealed_secret) VALUES (:userId, :secret)",
            new MapSqlParameterSource("userId", userId).addValue("secret", sealedSecret));
    }

    /** 인증 앱을 없앤다. 그 앱으로 확인한 로그인도 모두 다시 확인해야 한다. */
    void deleteMfa(String userId) {
        MapSqlParameterSource params = new MapSqlParameterSource("userId", userId);
        jdbc.update("DELETE FROM delegation_mfa WHERE user_id = :userId", params);
        jdbc.update("UPDATE auth_login_states SET mfa_verified_at = NULL WHERE user_id = :userId", params);
    }

    void recordMfaFailure(String userId, int failedAttempts, Instant lockedUntil) {
        jdbc.update("UPDATE delegation_mfa SET failed_attempts = :failed, locked_until = :until WHERE user_id = :userId",
            new MapSqlParameterSource("userId", userId).addValue("failed", failedAttempts)
                .addValue("until", utc(lockedUntil), Types.TIMESTAMP));
    }

    void recordMfaSuccess(String userId, String loginKey, long step, Instant now) {
        jdbc.update("UPDATE delegation_mfa SET last_step = :step, failed_attempts = 0, locked_until = NULL,"
                + " confirmed_at = COALESCE(confirmed_at, :now) WHERE user_id = :userId",
            new MapSqlParameterSource("userId", userId).addValue("step", step).addValue("now", utc(now)));
        saveLoginState(userId, loginKey, "mfa_verified_at", utc(now), now);
    }

    // ---------------------------------------------------------------- 로그인별 상태

    Optional<Instant> mfaVerifiedAt(String userId, String loginKey) {
        return loginState(userId, loginKey, "mfa_verified_at", LocalDateTime.class)
            .map(value -> value.toInstant(ZoneOffset.UTC));
    }

    Optional<ViewMode> viewMode(String userId, String loginKey) {
        return loginState(userId, loginKey, "view_mode", String.class).map(ViewMode::valueOf);
    }

    void saveViewMode(String userId, String loginKey, ViewMode mode, Instant now) {
        saveLoginState(userId, loginKey, "view_mode", mode.name(), now);
    }

    private <T> Optional<T> loginState(String userId, String loginKey, String column, Class<T> type) {
        return jdbc.queryForList("SELECT " + column + " FROM auth_login_states WHERE login_id = :loginId"
                + " AND user_id = :userId AND " + column + " IS NOT NULL",
            new MapSqlParameterSource("loginId", loginKey).addValue("userId", userId), type).stream().findFirst();
    }

    /** 다른 칸은 그대로 둔다. */
    private void saveLoginState(String userId, String loginKey, String column, Object value, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource("loginId", loginKey).addValue("userId", userId)
            .addValue("value", value).addValue("now", utc(now)).addValue("before", utc(now.minus(LOGIN_STATE_KEPT)));
        jdbc.update("DELETE FROM auth_login_states WHERE user_id = :userId AND created_at < :before", params);
        jdbc.update("INSERT INTO auth_login_states (login_id, user_id, " + column + ", created_at)"
            + " VALUES (:loginId, :userId, :value, :now) ON DUPLICATE KEY UPDATE " + column + " = :value", params);
    }

    // ---------------------------------------------------------------- 이력

    void audit(DelegationAction action, GrantType type, String inviteId, String actorId, String targetId, Instant now) {
        jdbc.update("INSERT INTO delegation_audit"
                + " (audit_action, grant_type, invite_id, actor_user_id, target_user_id, created_at)"
                + " VALUES (:action, :type, :inviteId, :actor, :target, :now)",
            new MapSqlParameterSource("action", action.name())
                .addValue("type", type == null ? null : type.name(), Types.VARCHAR)
                .addValue("inviteId", inviteId, Types.VARCHAR)
                .addValue("actor", actorId, Types.VARCHAR)
                .addValue("target", targetId, Types.VARCHAR)
                .addValue("now", utc(now)));
    }

    List<AuditView> auditPage(int limit, long offset) {
        return jdbc.query("SELECT audit_id, audit_action, grant_type, invite_id, actor_user_id, target_user_id, created_at"
                + " FROM delegation_audit ORDER BY audit_id DESC LIMIT :limit OFFSET :offset",
            new MapSqlParameterSource("limit", limit).addValue("offset", offset),
            (rs, row) -> {
                String type = rs.getString("grant_type");
                return new AuditView(rs.getString("audit_id"), DelegationAction.valueOf(rs.getString("audit_action")),
                    type == null ? null : GrantType.valueOf(type), rs.getString("invite_id"),
                    rs.getString("actor_user_id"), rs.getString("target_user_id"), instant(rs, "created_at"));
            });
    }

    long auditCount() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM delegation_audit", new MapSqlParameterSource(), Long.class);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- helpers

    private Optional<Invite> first(String sql, MapSqlParameterSource params) {
        return jdbc.query(sql, params, DelegationStore::toInvite).stream().findFirst();
    }

    private static Invite toInvite(ResultSet rs, int row) throws SQLException {
        return new Invite(rs.getString("invite_id"), rs.getString("email_mac"), rs.getString("masked_email"),
            GrantType.valueOf(rs.getString("grant_type")), rs.getString("invited_by"),
            instant(rs, "created_at"), instant(rs, "expires_at"), instant(rs, "signed_up_at"),
            rs.getString("signup_user_id"));
    }

    private static Grant toGrant(ResultSet rs, int row) throws SQLException {
        return new Grant(rs.getString("grant_id"), rs.getString("user_id"),
            GrantType.valueOf(rs.getString("grant_type")), rs.getString("granted_by"),
            rs.getLong("access_epoch"), instant(rs, "granted_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
