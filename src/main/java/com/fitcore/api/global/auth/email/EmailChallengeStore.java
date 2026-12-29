package com.fitcore.api.global.auth.email;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/**
 * 메일로 보내는 확인 코드(V40). 코드를 맞힌 사람은 그 메일함의 주인으로 본다.
 *
 * <p>코드는 요청한 브라우저가 받은 challengeId 와 함께일 때만 쓸 수 있다. 8글자(약 40비트)를 10번까지만 맞혀 볼 수 있다.
 * DB 에는 서버 키로 만든 HMAC 만 있어 DB 만으로는 코드를 알아낼 수 없다.
 */
@Component
class EmailChallengeStore {
    static final Duration VALID_FOR = Duration.ofMinutes(10);
    static final int MAX_ATTEMPTS = 10;
    /** 헷갈리는 0, 1, I, L, O 는 뺀다. */
    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private static final int CODE_LENGTH = 8;
    private static final Pattern IGNORED = Pattern.compile("[\\s-]");
    private static final String MAC_ALGORITHM = "HmacSHA256";
    /** 같은 키를 쓰는 다른 서명과 용도를 나눈다. */
    private static final String MAC_PURPOSE = "fitcore/email-challenge/v1:";

    private final SecureRandom random = new SecureRandom();
    private final NamedParameterJdbcTemplate jdbc;
    private final SecretKeySpec key;

    enum Purpose { SIGNUP, RESET, LINK }

    /** @param code 메일로만 내보낸다. */
    record Issued(String challengeId, String code) {
        @Override
        public String toString() {
            return "Issued[redacted]";
        }
    }

    /** @param socialAccountId 연결을 시작한 로그인. LINK 가 아니면 null */
    record Challenge(String challengeId, String socialAccountId, long accessEpoch, LocalDateTime expiresAt) {
    }

    EmailChallengeStore(NamedParameterJdbcTemplate jdbc, @Value("${jwt.secret}") String secret) {
        this.jdbc = jdbc;
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), MAC_ALGORITHM);
    }

    Issued issue(Purpose purpose, String email) {
        return issue(purpose, email, null, 0);
    }

    Issued issue(Purpose purpose, String email, String socialAccountId, long accessEpoch) {
        byte[] id = new byte[16];
        random.nextBytes(id);
        String challengeId = HexFormat.of().formatHex(id);
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        jdbc.update("INSERT INTO email_challenges"
                + " (challenge_id, purpose, email, code_hash, social_account_id, access_epoch, expires_at)"
                + " VALUES (:id, :purpose, :email, :hash, :socialAccountId, :accessEpoch, :expiresAt)",
            new MapSqlParameterSource("id", challengeId).addValue("purpose", purpose.name()).addValue("email", email)
                .addValue("hash", hash(challengeId, code.toString())).addValue("socialAccountId", socialAccountId)
                .addValue("accessEpoch", accessEpoch).addValue("expiresAt", now().plus(VALID_FOR)));
        return new Issued(challengeId, code.toString());
    }

    /**
     * 코드를 한 번 맞혀 본다. 뒤의 처리가 되돌아가도 횟수는 남아야 하므로 트랜잭션 밖에서 부른다.
     *
     * @return 확인된 이메일 주소. 틀렸거나 만료됐거나 횟수를 넘겼으면 비어 있고, 어느 것인지는 알리지 않는다.
     */
    Optional<String> attempt(Purpose purpose, String challengeId, String code) {
        if (challengeId == null || code == null) {
            return Optional.empty();
        }
        MapSqlParameterSource params = new MapSqlParameterSource("id", challengeId).addValue("purpose", purpose.name())
            .addValue("max", MAX_ATTEMPTS).addValue("now", now());
        int counted = jdbc.update("UPDATE email_challenges SET attempts = attempts + 1"
            + " WHERE challenge_id = :id AND purpose = :purpose AND attempts < :max AND expires_at > :now", params);
        if (counted != 1) {
            return Optional.empty();
        }
        return jdbc.query("SELECT challenge_id, email, code_hash FROM email_challenges WHERE challenge_id = :id", params,
                // collation 때문에 다른 표기의 ID 로 찾았어도 같은 결과가 나오게 저장된 ID 로 계산한다.
                (rs, row) -> matches(rs.getString("code_hash"), rs.getString("challenge_id"), code)
                    ? Optional.of(rs.getString("email")) : Optional.<String>empty())
            .stream().flatMap(Optional::stream).findFirst();
    }

    /**
     * 맞힌 코드를 쓴다. 트랜잭션이 되돌아가면 코드도 다시 쓸 수 있다. 같은 주소의 같은 용도 요청은 여기서 차례로 처리되고
     * 나머지 코드도 함께 끝난다. 다른 행을 잠그기 전에 불러야 한다.
     */
    Optional<Challenge> take(Purpose purpose, String challengeId, String email) {
        MapSqlParameterSource params =
            new MapSqlParameterSource("email", email).addValue("purpose", purpose.name());
        List<Challenge> open = PtSessionLocks.acquire(() -> jdbc.query(
            "SELECT challenge_id, social_account_id, access_epoch, expires_at FROM email_challenges"
                + " WHERE email = :email AND purpose = :purpose ORDER BY challenge_id FOR UPDATE", params,
            (rs, row) -> new Challenge(rs.getString("challenge_id"), rs.getString("social_account_id"),
                rs.getLong("access_epoch"), rs.getObject("expires_at", LocalDateTime.class))));
        Optional<Challenge> taken = open.stream().filter(each -> each.challengeId().equalsIgnoreCase(challengeId))
            .filter(each -> now().isBefore(each.expiresAt())).findFirst();
        taken.ifPresent(each ->
            jdbc.update("DELETE FROM email_challenges WHERE email = :email AND purpose = :purpose", params));
        return taken;
    }

    /** 가입하지 않은 사람의 주소를 남겨 두지 않는다. */
    @Scheduled(fixedDelay = 10, initialDelay = 10, timeUnit = TimeUnit.MINUTES)
    void deleteExpired() {
        jdbc.update("DELETE FROM email_challenges WHERE expires_at <= :now", new MapSqlParameterSource("now", now()));
    }

    private boolean matches(String storedHash, String challengeId, String code) {
        String normalized = IGNORED.matcher(code).replaceAll("").toUpperCase(Locale.ROOT);
        return MessageDigest.isEqual(hash(challengeId, normalized).getBytes(StandardCharsets.US_ASCII),
            storedHash.getBytes(StandardCharsets.US_ASCII));
    }

    private String hash(String challengeId, String code) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(
                mac.doFinal((MAC_PURPOSE + challengeId + ":" + code).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
