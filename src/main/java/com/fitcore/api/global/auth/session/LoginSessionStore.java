package com.fitcore.api.global.auth.session;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/** 로그인 세션의 SQL. 모두 트랜잭션 안에서 호출해야 한다. */
@Component
@RequiredArgsConstructor
class LoginSessionStore {
    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 같은 로그인으로 이미 만들었으면 아무것도 바꾸지 않고 false 를 준다.
     * 유일 제약 오류로 알아내면 MariaDB 드라이버가 login_id 를 로그에 남기므로 행이 생겼는지로 확인한다.
     */
    boolean create(LoginSession session) {
        jdbc.update("INSERT INTO login_sessions (session_id, login_id, user_id, social_account_id, access_epoch,"
                + " login_at, expires_at, current_hash, rotated_at)"
                + " VALUES (:sessionId, :loginId, :userId, :socialAccountId, :accessEpoch,"
                + " :loginAt, :expiresAt, :currentHash, :rotatedAt)"
                + " ON DUPLICATE KEY UPDATE login_id = login_id",
            new MapSqlParameterSource()
                .addValue("sessionId", session.sessionId())
                .addValue("loginId", session.loginId())
                .addValue("userId", session.userId())
                .addValue("socialAccountId", session.socialAccountId())
                .addValue("accessEpoch", session.accessEpoch())
                .addValue("loginAt", utc(session.loginAt()))
                .addValue("expiresAt", utc(session.expiresAt()))
                .addValue("currentHash", session.currentHash())
                .addValue("rotatedAt", utc(session.rotatedAt())));
        return lock(session.sessionId()).isPresent();
    }

    Optional<LoginSession> lock(String sessionId) {
        return PtSessionLocks.acquire(() -> jdbc.query(
            "SELECT * FROM login_sessions WHERE session_id = :sessionId FOR UPDATE",
            new MapSqlParameterSource("sessionId", sessionId), (rs, row) -> toSession(rs))).stream().findFirst();
    }

    /** lock() 으로 읽은 세션이어야 한다. */
    void rotate(LoginSession session, String nextHash, Instant now) {
        jdbc.update("UPDATE login_sessions SET previous_hash = :previousHash, current_hash = :nextHash,"
                + " rotated_at = :now WHERE session_id = :sessionId",
            new MapSqlParameterSource("sessionId", session.sessionId())
                .addValue("previousHash", session.currentHash())
                .addValue("nextHash", nextHash)
                .addValue("now", utc(now)));
    }

    void revoke(String sessionId, Instant now) {
        jdbc.update("UPDATE login_sessions SET revoked_at = :now WHERE session_id = :sessionId AND revoked_at IS NULL",
            new MapSqlParameterSource("sessionId", sessionId).addValue("now", utc(now)));
    }

    void deleteExpired(String userId, Instant now) {
        jdbc.update("DELETE FROM login_sessions WHERE user_id = :userId AND expires_at <= :now",
            new MapSqlParameterSource("userId", userId).addValue("now", utc(now)));
    }

    private static LoginSession toSession(ResultSet rs) throws SQLException {
        return new LoginSession(
            rs.getString("session_id"), rs.getString("login_id"), rs.getString("user_id"),
            rs.getString("social_account_id"), rs.getLong("access_epoch"),
            instant(rs, "login_at"), instant(rs, "expires_at"),
            rs.getString("current_hash"), rs.getString("previous_hash"), instant(rs, "rotated_at"),
            rs.getObject("revoked_at", LocalDateTime.class) != null);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
