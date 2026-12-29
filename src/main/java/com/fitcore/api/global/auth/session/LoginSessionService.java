package com.fitcore.api.global.auth.session;

import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.auth.jwt.TokenProvider.AccessToken;

/**
 * 소셜 로그인 하나를 최대 30일 동안 이어 준다. 끝나는 시각은 로그인할 때 정해지고 갱신해도 늘어나지 않는다.
 *
 * <p>갱신할 때마다 쿠키의 값을 바꾼다. 바꾼 지 60초 안에는 바로 전 값도 같은 새 값을 돌려받으므로 동시에 갱신한 탭이나
 * 응답을 잃은 요청이 로그아웃되지 않는다. 그 뒤에 예전 값이 오면 훔친 값으로 보고 세션을 끝낸다.
 */
@Slf4j
@Service
public class LoginSessionService {
    static final Duration LIFETIME = Duration.ofDays(30);
    static final Duration ROTATION_GRACE = Duration.ofSeconds(60);

    private final SecureRandom random = new SecureRandom();
    private final LoginSessionStore store;
    private final TokenProvider tokens;
    private final Key key;

    public LoginSessionService(
        LoginSessionStore store, TokenProvider tokens, @Value("${jwt.secret}") String secret) {
        this.store = store;
        this.tokens = tokens;
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), RefreshCredential.MAC_ALGORITHM);
    }

    /** @param credential 쿠키로만 내보낸다. */
    public record Issued(AccessToken access, String credential, Instant expiresAt) {
    }

    /**
     * 방금 한 소셜 로그인의 토큰을 세션으로 한 번만 바꾼다. 갱신으로 받은 토큰에는 loginId 가 없어 다시 바꿀 수 없다.
     *
     * @param replaced 이 브라우저에 남아 있던 쿠키. 새 세션을 만들면 예전 세션을 끝낸다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Issued exchange(Authentication authentication, String replaced) {
        if (!(authentication.getPrincipal() instanceof PrincipalDetails login)
            || login.getLoginId() == null || login.getSocialAccountId() == null || !login.hasFreshLogin()) {
            throw LoginSessionException.proofInvalid();
        }
        Instant now = now();
        RefreshCredential credential = RefreshCredential.create(random);
        LoginSession session = new LoginSession(credential.sessionId(), login.getLoginId(),
            login.getUser().getUserId(), login.getSocialAccountId(), login.getTokenEpoch(),
            login.getLoginAt(), login.getLoginAt().plus(LIFETIME), credential.hash(), null, now, false);

        store.deleteExpired(session.userId(), now);
        try {
            store.create(session);
        } catch (DuplicateKeyException e) {
            throw LoginSessionException.proofUsed();
        }
        RefreshCredential.parse(replaced).ifPresent(old -> store.revoke(old.sessionId(), now));
        return new Issued(renew(session), credential.value(), session.expiresAt());
    }

    /**
     * 새 액세스 토큰과 다음 쿠키 값을 준다. 끝난 세션이면 비어 있다.
     * 예외로 알리면 방금 기록한 세션 종료까지 롤백되므로 값으로 돌려준다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Issued> refresh(String rawCredential) {
        RefreshCredential presented = RefreshCredential.parse(rawCredential).orElse(null);
        LoginSession session = presented == null ? null : store.lock(presented.sessionId()).orElse(null);
        Instant now = now(); // 잠금을 기다린 시간도 센다.
        if (session == null || session.revoked() || !now.isBefore(session.expiresAt())) {
            return Optional.empty();
        }

        boolean justRotated = now.isBefore(session.rotatedAt().plus(ROTATION_GRACE));
        boolean current = presented.matches(session.currentHash());
        if (!current && !(justRotated && presented.matches(session.previousHash()))) {
            log.warn("event=login_session_revoked reason=credential_reused");
            store.revoke(session.sessionId(), now);
            return Optional.empty();
        }

        AccessToken access;
        try {
            access = renew(session);
        } catch (AuthenticationException e) {
            log.info("event=login_session_revoked reason=account_changed");
            store.revoke(session.sessionId(), now);
            return Optional.empty();
        }

        // 방금 바꾼 값은 그대로 돌려준다. 60초 안에 두 번 바뀌면 늦게 온 탭의 값이 두 세대 전이 되어 로그아웃된다.
        RefreshCredential next = current && justRotated ? presented : presented.next(key);
        if (current && !justRotated) {
            store.rotate(session, next.hash(), now);
        } else if (!next.matches(session.currentHash())) {
            throw LoginSessionException.busy(); // 값을 바꾼 직후 서버 키가 바뀌었다.
        }
        return Optional.of(new Issued(access, next.value(), session.expiresAt()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void logout(String rawCredential) {
        RefreshCredential.parse(rawCredential)
            .flatMap(credential -> store.lock(credential.sessionId()))
            .ifPresent(session -> store.revoke(session.sessionId(), now()));
    }

    private AccessToken renew(LoginSession session) {
        return tokens.renew(session.userId(), session.socialAccountId(), session.accessEpoch(),
            session.loginAt(), session.expiresAt(), session.loginId());
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
