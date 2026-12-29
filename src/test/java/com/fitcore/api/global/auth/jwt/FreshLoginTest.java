package com.fitcore.api.global.auth.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/** 로그인 토큰의 서명된 iat 로만 "방금 로그인했는지"를 판단한다. */
class FreshLoginTest {
    private static final String SECRET = "synthetic-fresh-login-secret-for-hs512-that-is-long-enough-2026-padding";
    private static final Key KEY = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    private static final String EMAIL = "fresh@fitcore.test";

    private final UserProfileEntity user =
        UserProfileEntity.builder().email(EMAIL).status(UserStatus.ACTIVE).build();
    private final TrainerAccess access = mock(TrainerAccess.class);
    private TokenProvider tokens;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(user, "userId", "user-1"); // 저장된 사용자처럼 id 가 있어야 한다.
        UserRepository users = mock(UserRepository.class);
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(access.linkedLogin("user-1", "social-1")).thenReturn(true); // 이 사용자에게 연결된 로그인은 이것 하나다.
        tokens = new TokenProvider(SECRET, 3600, users, access);
        tokens.init();
    }

    @Test
    void aTokenIssuedAtLoginCarriesASignedIssueTimeAndIsFresh() {
        Instant before = Instant.now().minusSeconds(1); // iat 는 초 단위로 버림한다.
        String token = loginToken("social-1");

        Claims claims = Jwts.parserBuilder().setSigningKey(KEY).build().parseClaimsJws(token).getBody();
        assertThat(claims.getIssuedAt().toInstant()).isBetween(before, Instant.now());

        PrincipalDetails authenticated = authenticate(token);
        assertThat(authenticated.hasFreshLogin()).isTrue();
        assertThat(authenticated.getSocialAccountId()).isEqualTo("social-1");
    }

    @ParameterizedTest
    @CsvSource({"0,true", "-1,true", "-290,true", "-310,false", "-3000,false", "30,false", "3600,false"})
    void onlyTheLastFiveMinutesAreFresh(long issuedSecondsFromNow, boolean fresh) {
        String token = signed(Instant.now().plusSeconds(issuedSecondsFromNow));

        assertThat(tokens.validateToken(token)).isTrue();
        assertThat(authenticate(token).hasFreshLogin()).isEqualTo(fresh);
    }

    @Test
    void aTokenWithoutAnIssueTimeStillLogsInButIsNotFresh() {
        PrincipalDetails authenticated = authenticate(signed(null));

        assertThat(authenticated.getUser()).isSameAs(user);
        assertThat(authenticated.hasFreshLogin()).isFalse();
    }

    /** 방금 발급돼 서명과 iat 가 유효해도, 로그인에 쓴 소셜 계정이 지금 이 사용자의 것이 아니면 인증되지 않는다. */
    @Test
    void aFreshTokenOfALoginThatIsNotLinkedToTheUserIsRefused() {
        for (String notLinked : List.of("social-2", "SOCIAL-1", "social-1 ", "")) {
            assertRefused(loginToken(notLinked));
        }

        String token = loginToken("social-1");
        assertThat(authenticate(token).hasFreshLogin()).isTrue();
        when(access.linkedLogin("user-1", "social-1")).thenReturn(false); // 그 사이 연결을 해제했다.
        assertRefused(token);
    }

    /** 서명을 확인한 토큰에서 온 값이 아니면 모두 false 다. */
    @Test
    void principalsThatDidNotComeFromATokenAreNotFresh() {
        assertThat(new PrincipalDetails(user).hasFreshLogin()).isFalse();
        assertThat(new PrincipalDetails(user, Map.of("iat", Instant.now().getEpochSecond())).hasFreshLogin()).isFalse();
        assertThat(new PrincipalDetails(user, Map.of(), "social-1").hasFreshLogin()).isFalse();
    }

    @Test
    void aRewrittenIssueTimeBreaksTheSignature() {
        String[] old = signed(Instant.now().minusSeconds(600)).split("\\.");
        String[] fresh = signed(Instant.now()).split("\\.");

        assertThat(tokens.validateToken(old[0] + "." + fresh[1] + "." + old[2])).isFalse();
    }

    private void assertRefused(String token) {
        assertThat(tokens.validateToken(token)).isTrue();
        assertThatThrownBy(() -> authenticate(token)).isInstanceOf(CredentialsExpiredException.class);
    }

    private String loginToken(String socialAccountId) {
        PrincipalDetails login = new PrincipalDetails(user, Map.of(), socialAccountId);
        return tokens.createToken(new UsernamePasswordAuthenticationToken(login, null, login.getAuthorities()), null);
    }

    private PrincipalDetails authenticate(String token) {
        return (PrincipalDetails) tokens.getAuthentication(token).getPrincipal();
    }

    private static String signed(Instant issuedAt) {
        return Jwts.builder().setSubject(EMAIL).claim("uid", "user-1").claim("auth", "ROLE_USER")
            .setIssuedAt(issuedAt == null ? null : Date.from(issuedAt))
            .setExpiration(Date.from(Instant.now().plusSeconds(600)))
            .signWith(KEY, SignatureAlgorithm.HS512).compact();
    }
}
