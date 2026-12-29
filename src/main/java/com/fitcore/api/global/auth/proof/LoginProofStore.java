package com.fitcore.api.global.auth.proof;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 소셜 로그인 직후의 토큰을 주소에 싣지 않도록 서버 메모리에 두고, 대신 한 번만 쓰는 코드를 준다.
 *
 * <p>코드 원문은 보관하지 않고 해시로 찾는다. 서버 한 대에서만 동작하며, 다시 시작하면 아직 쓰지 않은 코드는 사라진다.
 */
@Component
public class LoginProofStore {
    static final Duration VALID_FOR = Duration.ofMinutes(2);
    static final int CAPACITY = 10_000;
    private static final int CODE_BYTES = 32;

    private final SecureRandom random = new SecureRandom();
    /** 코드의 해시 → 로그인. 발급한 순서대로 둔다. */
    private final LinkedHashMap<String, Proof> byHash = new LinkedHashMap<>();
    private Clock clock = Clock.systemUTC();

    /** @param loginJwt 이미 쓴 코드면 null. "이미 씀"과 "모르는 코드"를 구분하려고 만료될 때까지 남긴다. */
    private record Proof(String loginJwt, Instant expiresAt) {
    }

    /** @return base64url 43글자. 로그인 결과를 돌려보내는 주소의 # 뒤에만 싣는다. */
    public String issue(String loginJwt) {
        byte[] bytes = new byte[CODE_BYTES];
        random.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        synchronized (byHash) {
            removeExpired();
            if (byHash.size() >= CAPACITY) {
                byHash.pollFirstEntry();
            }
            byHash.put(hash(code), new Proof(loginJwt, clock.instant().plus(VALID_FOR)));
        }
        return code;
    }

    /** 코드를 소모하고 로그인 토큰을 돌려준다. 같은 코드로 동시에 불러도 한 번만 성공한다. */
    String redeem(String code) {
        String hash = hash(code);
        synchronized (byHash) {
            Proof proof = byHash.get(hash);
            if (proof == null || expired(proof)) {
                throw LoginProofException.invalid();
            }
            if (proof.loginJwt() == null) {
                throw LoginProofException.used();
            }
            byHash.put(hash, new Proof(null, proof.expiresAt()));
            return proof.loginJwt();
        }
    }

    /** 만료된 코드는 이미 쓸 수 없다. 다음 로그인이 없어도 토큰이 메모리에 남지 않게 지운다. */
    @Scheduled(fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
    void removeExpired() {
        synchronized (byHash) {
            byHash.values().removeIf(this::expired);
        }
    }

    private boolean expired(Proof proof) {
        return !clock.instant().isBefore(proof.expiresAt());
    }

    private static String hash(String code) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
