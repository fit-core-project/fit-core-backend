package com.fitcore.api.global.auth.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/** 두 종류의 토큰이 서로 통하지 않고, 샌드박스 토큰은 소유자의 로그인보다 오래 가지 않는다. */
class SandboxTokensTest {
    private static final String SECRET = "synthetic-sandbox-token-secret-for-hs512-that-is-long-enough-2026-padding";
    private static final Key KEY = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));

    private final Instant now = Instant.now();
    private final UserRepository users = mock(UserRepository.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final UserProfileEntity owner = user("owner-id", null, null);
    private final UserProfileEntity persona = user("persona-id", "owner-id", SandboxPersona.MEMBER_1);
    private TokenProvider ordinary;
    private SandboxTokens tokens;

    @BeforeEach
    void setUp() {
        when(users.findById("owner-id")).thenReturn(Optional.of(owner));
        when(users.findByEmail(anyString())).thenReturn(Optional.of(owner));
        when(access.linkedLogin("owner-id", "social-id")).thenReturn(true);
        when(access.loginSessionActive("owner-id", "login-id")).thenReturn(Optional.of(true));
        ordinary = new TokenProvider(SECRET, 3600, users, access);
        ordinary.init();
        tokens = at(now);
    }

    @Test
    void aTokenOpensAsTheOwnersLoginAndItsPersona() {
        ReflectionTestUtils.setField(persona, "accessEpoch", 7L);
        for (String login : new String[] {ownerToken("ls", "login-id", Duration.ofHours(1)),
            ownerToken("jti", "login-id", Duration.ofHours(1))}) {
            SandboxTokens.Opened opened = tokens.open(tokens.issue(login, persona).value()).orElseThrow();

            assertThat(opened.userId()).isEqualTo("persona-id");
            assertThat(opened.persona()).isEqualTo(SandboxPersona.MEMBER_1);
            assertThat(opened.epoch()).isEqualTo(7);
            PrincipalDetails verified = (PrincipalDetails) opened.owner().getPrincipal();
            assertThat(verified.getUser()).isSameAs(owner);
            assertThat(verified.getSocialAccountId()).isEqualTo("social-id");
            assertThat(verified.hasFreshLogin()).as("It can never stand in for a new social login").isFalse();
        }
    }

    @Test
    void neitherKindOfTokenIsAcceptedAsTheOther() {
        String login = ownerToken("ls", "login-id", Duration.ofHours(1));
        String sandbox = tokens.issue(login, persona).value();
        assertThat(ordinary.validateToken(login)).isTrue();
        clearInvocations(users, access);

        assertThat(ordinary.validateToken(sandbox)).isFalse();
        assertThatThrownBy(() -> ordinary.getAuthentication(sandbox)).isInstanceOf(io.jsonwebtoken.JwtException.class);
        assertThat(tokens.open(login)).isEmpty();
        for (String garbage : new String[] {"", " ", "a.b.c", "null", sandbox + "x", sandbox.substring(1)}) {
            assertThat(tokens.open(garbage)).as(garbage).isEmpty();
        }
        verifyNoInteractions(users, access); // 서명이 틀린 값은 DB 까지 가지 않는다.
    }

    @Test
    void itLastsFifteenMinutesAtMostAndNeverLongerThanTheOwnersToken() {
        Instant start = now.truncatedTo(ChronoUnit.SECONDS);
        assertThat(tokens.issue(ownerToken("ls", "login-id", Duration.ofHours(1)), persona).expiresAt())
            .isEqualTo(start.plus(Duration.ofMinutes(15)));

        SandboxTokens.Issued issued = tokens.issue(ownerToken("ls", "login-id", Duration.ofMinutes(5)), persona);
        assertThat(issued.expiresAt()).isEqualTo(start.plus(Duration.ofMinutes(5)));
        assertThat(at(issued.expiresAt().minusMillis(1)).open(issued.value())).isPresent();
        assertThatThrownBy(() -> at(issued.expiresAt().plusMillis(1)).open(issued.value()))
            .isInstanceOf(CredentialsExpiredException.class);
    }

    @Test
    void theOwnersLoginIsCheckedAgainEveryTimeItIsOpened() {
        String token = tokens.issue(ownerToken("ls", "login-id", Duration.ofHours(1)), persona).value();
        assertThat(tokens.open(token)).isPresent();

        when(access.loginSessionActive("owner-id", "login-id")).thenReturn(Optional.of(false));
        expectEnded(token);
        when(access.loginSessionActive("owner-id", "login-id")).thenReturn(Optional.empty());
        expectEnded(token);
        when(access.loginSessionActive("owner-id", "login-id")).thenReturn(Optional.of(true));
        when(access.linkedLogin("owner-id", "social-id")).thenReturn(false);
        expectEnded(token);
        when(access.linkedLogin("owner-id", "social-id")).thenReturn(true);
        ReflectionTestUtils.setField(owner, "accessEpoch", 5L);
        ReflectionTestUtils.setField(owner, "minTokenEpoch", 5L);
        expectEnded(token);
        ReflectionTestUtils.setField(owner, "minTokenEpoch", 0L);
        assertThat(tokens.open(token)).isPresent();
        when(users.findById("owner-id")).thenReturn(Optional.empty());
        expectEnded(token);
    }

    /** 끝낼 수 있는 로그인이 아니거나, 다른 사람의 합성 계정이거나, 그사이 만료됐으면 만들지 않는다. */
    @Test
    void onlyARevocableLoginOfThisSandboxesOwnerCanIssue() {
        for (String login : new String[] {null, "", "a.b.c", ownerToken("ls", "login-id", Duration.ofSeconds(-1)),
            signed(Map.of("uid", "owner-id", "sid", "social-id")), signed(Map.of("uid", "owner-id", "ls", "login-id"))}) {
            assertThatThrownBy(() -> tokens.issue(login, persona)).as(login)
                .isInstanceOf(CredentialsExpiredException.class);
        }
        String login = ownerToken("ls", "login-id", Duration.ofHours(1));
        for (UserProfileEntity other : new UserProfileEntity[] {owner, user("real-id", null, null),
            user("other-id", "another-owner", SandboxPersona.MEMBER_1)}) {
            assertThatThrownBy(() -> tokens.issue(login, other)).isInstanceOf(IllegalArgumentException.class);
        }
        String sandbox = tokens.issue(login, persona).value();
        assertThatThrownBy(() -> tokens.issue(sandbox, persona)).as("A persona cannot extend itself")
            .isInstanceOf(CredentialsExpiredException.class);
    }

    private void expectEnded(String token) {
        assertThatThrownBy(() -> tokens.open(token)).isInstanceOf(AuthenticationException.class);
    }

    private SandboxTokens at(Instant time) {
        return new SandboxTokens(ordinary, SECRET, Clock.fixed(time, ZoneOffset.UTC));
    }

    private String ownerToken(String loginClaim, String loginId, Duration validFor) {
        return Jwts.builder().setClaims(Map.of("sub", "owner@fitcore.test", "uid", "owner-id", "sid", "social-id",
                "aep", 0, loginClaim, loginId))
            .setIssuedAt(Date.from(now)).setExpiration(Date.from(now.plus(validFor)))
            .signWith(KEY, SignatureAlgorithm.HS512).compact();
    }

    private String signed(Map<String, Object> claims) {
        return Jwts.builder().setClaims(claims).setExpiration(Date.from(now.plusSeconds(600)))
            .signWith(KEY, SignatureAlgorithm.HS512).compact();
    }

    private static UserProfileEntity user(String userId, String sandboxOwnerId, SandboxPersona persona) {
        UserProfileEntity user = UserProfileEntity.builder().email(userId + "@fitcore.test")
            .status(UserStatus.ACTIVE).build();
        ReflectionTestUtils.setField(user, "userId", userId);
        ReflectionTestUtils.setField(user, "sandboxOwnerId", sandboxOwnerId);
        ReflectionTestUtils.setField(user, "sandboxPersona", persona);
        return user;
    }
}
