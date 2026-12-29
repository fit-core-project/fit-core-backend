package com.fitcore.api.global.auth.email;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/**
 * 이메일 로그인의 SQL. 주소는 social_accounts 에, 비밀번호 해시는 email_credentials(V40)에 있다.
 * 예전에 만든 표와 콜레이션이 다르면 MariaDB 가 조인을 거부하므로 표마다 따로 읽는다.
 */
@Component
@RequiredArgsConstructor
class EmailCredentialStore {
    private final NamedParameterJdbcTemplate jdbc;

    record EmailLogin(String socialAccountId, String userId) {
    }

    Optional<EmailLogin> find(String email) {
        return find(email, "");
    }

    /** 다른 모듈과 같은 순서로 사용자 행을 먼저 잠근다. 트랜잭션 안에서 불러야 한다. */
    Optional<EmailLogin> lock(String email) {
        Optional<String> userId = find(email).map(EmailLogin::userId);
        userId.ifPresent(id -> PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT user_id FROM user_profiles WHERE user_id = :userId FOR UPDATE",
            new MapSqlParameterSource("userId", id), String.class)));
        // 기다리는 동안 해제됐거나 다른 계정으로 옮겨졌으면 잠근 계정의 것이 아니다.
        return userId.flatMap(id -> PtSessionLocks.acquire(() -> find(email, " FOR UPDATE"))
            .filter(login -> login.userId().equals(id)));
    }

    Optional<String> passwordHash(EmailLogin login) {
        return jdbc.queryForList("SELECT password_hash FROM email_credentials WHERE social_account_id = :id",
            new MapSqlParameterSource("id", login.socialAccountId()), String.class).stream().findFirst();
    }

    EmailLogin create(String userId, String email, String passwordHash) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id, created_at, updated_at)"
                + " VALUES (:id, :userId, :provider, :email, :now, :now)",
            new MapSqlParameterSource("id", id).addValue("userId", userId)
                .addValue("provider", OwnerLinkService.EMAIL).addValue("email", email)
                .addValue("now", LocalDateTime.now())); // JPA 감사 기능과 같은 서버 시간대
        insertPassword(id, passwordHash);
        return new EmailLogin(id, userId);
    }

    /**
     * 비밀번호를 정하고 이 이메일 로그인으로 만든 토큰, 세션, 아직 바꾸지 않은 로그인 코드를 모두 끝낸다.
     *
     * <p>모두 로그인 행의 ID 에 묶여 있으므로 ID 를 새로 주면 끝난다. 계정의 epoch 를 올리면 다른 소셜 로그인과 트레이너
     * 연결까지 끊긴다. 잠근 로그인이어야 한다.
     */
    void replacePassword(EmailLogin login, String passwordHash) {
        String next = UUID.randomUUID().toString();
        MapSqlParameterSource params = new MapSqlParameterSource("id", login.socialAccountId())
            .addValue("next", next).addValue("userId", login.userId()).addValue("now", LocalDateTime.now());
        jdbc.update("DELETE FROM email_credentials WHERE social_account_id = :id", params);
        int renewed = jdbc.update(
            "UPDATE social_accounts SET id = :next, updated_at = :now WHERE id = :id AND user_id = :userId", params);
        if (renewed != 1) {
            throw EmailAuthException.busy();
        }
        insertPassword(next, passwordHash);
    }

    private void insertPassword(String socialAccountId, String passwordHash) {
        jdbc.update("INSERT INTO email_credentials (social_account_id, password_hash, changed_at)"
                + " VALUES (:id, :hash, :now)",
            new MapSqlParameterSource("id", socialAccountId).addValue("hash", passwordHash)
                .addValue("now", LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)));
    }

    /** DB collation 이 대소문자를 구분하지 않을 수 있어 주소는 Java 에서 한 번 더 정확히 비교한다. */
    private Optional<EmailLogin> find(String email, String suffix) {
        return jdbc.query("SELECT id, user_id, provider_id FROM social_accounts"
                    + " WHERE provider = :provider AND provider_id = :email" + suffix,
                new MapSqlParameterSource("provider", OwnerLinkService.EMAIL).addValue("email", email),
                (rs, row) -> email.equals(rs.getString("provider_id"))
                    ? Optional.of(new EmailLogin(rs.getString("id"), rs.getString("user_id")))
                    : Optional.<EmailLogin>empty())
            .stream().flatMap(Optional::stream).findFirst();
    }
}
