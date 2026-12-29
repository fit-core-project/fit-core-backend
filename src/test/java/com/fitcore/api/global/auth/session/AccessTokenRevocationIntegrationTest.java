package com.fitcore.api.global.auth.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import jakarta.servlet.http.Cookie;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.auth.proof.LoginProofStore;

/** 로그인 세션이 끝나면 이미 발급한 액세스 토큰도 만료를 기다리지 않고 거부된다. 실제 필터와 API, H2 를 쓴다. */
@SpringBootTest(properties = "app.frontend-url=http://localhost:3000")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccessTokenRevocationIntegrationTest {
    private static final String ORIGIN = "http://localhost:3000";
    private static final String SESSION_API = "/api/v1/auth/session/";
    private static final String COOKIE = "__Host-fitcore_session";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private LoginProofStore loginProofs;
    @Autowired
    private UserRepository users;
    @Autowired
    private JdbcTemplate jdbc;
    @Value("${jwt.secret}")
    private String secret;

    private Key key;
    private Account account;

    private record Account(UserProfileEntity user, String socialAccountId) {
    }

    private record Session(String access, String cookie) {
    }

    @BeforeEach
    void setUp() {
        key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        account = account();
    }

    @Test
    void logoutRevokesEveryAccessTokenOfThatLoginAndNoOther() throws Exception {
        String proof = login(account);
        Session exchanged = exchange(proof);
        Session refreshed = refresh(exchanged.cookie());
        Session otherDevice = exchange(login(account));
        String unexchanged = login(account);
        for (String token : List.of(proof, exchanged.access(), refreshed.access(), otherDevice.access(), unexchanged)) {
            assertAccepted(token);
        }

        logout(refreshed.cookie());

        for (String token : List.of(proof, exchanged.access(), refreshed.access())) {
            assertThat(tokens.validateToken(token)).as("서명과 만료는 아직 유효하다").isTrue();
            assertRefused(token);
        }
        assertAccepted(otherDevice.access());
        assertAccepted(refresh(otherDevice.cookie()).access());
        assertAccepted(unexchanged);
    }

    @Test
    void anExpiredOrDeletedSessionEndsItsAccessTokens() throws Exception {
        String proof = login(account);
        String access = exchange(proof).access();
        String loginId = claims(proof).getId();

        // DB 서버의 시간대와 상관없이 UTC 로 비교한다.
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("UPDATE login_sessions SET expires_at = ? WHERE login_id = ?", now.plusMinutes(1), loginId);
        assertAccepted(access);
        jdbc.update("UPDATE login_sessions SET expires_at = ? WHERE login_id = ?", now.minusSeconds(1), loginId);
        assertRefused(access);

        jdbc.update("DELETE FROM login_sessions WHERE login_id = ?", loginId);
        assertRefused(access);
    }

    /** 액세스 토큰은 브라우저 스크립트가 읽는다. 갱신 쿠키의 일부인 session_id 가 있으면 그것만으로 세션을 끝낼 수 있다. */
    @Test
    void aRenewedTokenNamesTheLoginButNeverTheRefreshSession() throws Exception {
        String proof = login(account);
        String loginId = claims(proof).getId();
        Session session = exchange(proof);
        String sessionId = sessionId(loginId);

        assertThat(claims(proof)).doesNotContainKey("ls");
        for (String access : List.of(session.access(), refresh(session.cookie()).access())) {
            assertThat(claims(access)).containsEntry("ls", loginId).doesNotContainKey("jti");
            String payload = new String(Base64.getUrlDecoder().decode(access.split("\\.")[1]), StandardCharsets.UTF_8);
            assertThat(payload).doesNotContain(sessionId).doesNotContain(session.cookie());
        }
    }

    /** 아직 로그인한 지 5분이 안 됐고 일회용 코드도 있으므로, 거부되는 이유는 갱신한 토큰이라는 것뿐이다. */
    @Test
    void aRenewedTokenCannotBeExchangedEvenRightAfterTheLogin() throws Exception {
        String access = exchange(login(account)).access();

        PrincipalDetails principal = (PrincipalDetails) tokens.getAuthentication(access).getPrincipal();
        assertThat(principal.hasFreshLogin()).isTrue();
        assertThat(principal.getLoginId()).isNull();
        mockMvc.perform(post(SESSION_API + "exchange").header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginProofs.issue(access)))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("LOGIN_PROOF_INVALID"));
        assertAccepted(access);
    }

    @Test
    void refreshingNeverMakesAnOldLoginFresh() throws Exception {
        String proof = login(account);
        Session session = exchange(proof);
        jdbc.update("UPDATE login_sessions SET login_at = ? WHERE login_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusMinutes(6), claims(proof).getId());

        String access = refresh(session.cookie()).access();

        assertAccepted(access);
        assertThat(((PrincipalDetails) tokens.getAuthentication(access).getPrincipal()).hasFreshLogin()).isFalse();
    }

    @Test
    void aSessionClaimThatIsNotALiveLoginOfThisUserIsRefused() throws Exception {
        String proof = login(account);
        String loginId = claims(proof).getId();
        Claims renewed = claims(exchange(proof).access());
        String othersProof = login(account());
        exchange(othersProof);
        assertAccepted(signed(renewed, Map.of())); // 바꾸지 않고 다시 서명하면 받아들인다.

        for (Object value : List.of("", " ", "null", 1, true, List.of(loginId), Map.of("id", loginId),
            loginId + " ", loginId.toUpperCase(), UUID.randomUUID().toString(), sessionId(loginId),
            claims(othersProof).getId())) {
            assertRefused(signed(renewed, Map.of("ls", value)));
        }
        // 갱신한 토큰이면서 로그인 증명일 수는 없다.
        assertRefused(signed(renewed, Map.of("jti", UUID.randomUUID().toString())));
        assertRefused(signed(renewed, Map.of("jti", loginId)));
    }

    /** 이 기능 전에 로그인한 토큰에는 jti 도 세션도 없다. 같은 사용자가 로그아웃해도 만료될 때까지 유효하다. */
    @Test
    void tokensWithoutASessionStayValid() throws Exception {
        Instant now = Instant.now();
        Map<String, Object> legacy = Map.of("sub", account.user().getEmail(), "auth", "ROLE_USER",
            "uid", account.user().getUserId(), "aep", 0, "sid", account.socialAccountId(),
            "iat", now.getEpochSecond(), "exp", now.plusSeconds(600).getEpochSecond());
        String current = signed(legacy, Map.of());
        Map<String, Object> older = new HashMap<>(legacy);
        older.keySet().removeAll(List.of("aep", "sid", "iat"));
        String oldest = signed(older, Map.of());

        assertAccepted(current);
        assertAccepted(oldest);
        logout(exchange(login(account)).cookie());

        assertAccepted(current);
        assertAccepted(oldest);
    }

    private Account account() {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), UUID.randomUUID().toString());
        return new Account(user, socialAccountId);
    }

    /** 서버에만 두는 로그인 토큰. */
    private String login(Account who) {
        PrincipalDetails login = new PrincipalDetails(who.user(), Map.of(), who.socialAccountId());
        return tokens.createToken(new UsernamePasswordAuthenticationToken(login, null, login.getAuthorities()), null);
    }

    private Session exchange(String proof) throws Exception {
        return session(mockMvc.perform(post(SESSION_API + "exchange").header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginProofs.issue(proof)))
            .andExpect(status().isOk()).andReturn().getResponse());
    }

    private Session refresh(String cookie) throws Exception {
        return session(mockMvc.perform(post(SESSION_API + "refresh").header(HttpHeaders.ORIGIN, ORIGIN)
                .cookie(new Cookie(COOKIE, cookie)))
            .andExpect(status().isOk()).andReturn().getResponse());
    }

    private void logout(String cookie) throws Exception {
        mockMvc.perform(post(SESSION_API + "logout").header(HttpHeaders.ORIGIN, ORIGIN)
            .cookie(new Cookie(COOKIE, cookie))).andExpect(status().isNoContent());
    }

    private static Session session(MockHttpServletResponse response) throws Exception {
        String setCookie = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).startsWith(COOKIE + "=");
        return new Session(new ObjectMapper().readTree(response.getContentAsString()).get("accessToken").asText(),
            setCookie.substring(COOKIE.length() + 1, setCookie.indexOf(';')));
    }

    private void assertAccepted(String token) throws Exception {
        mockMvc.perform(get("/api/profile/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
            .andExpect(status().isOk());
    }

    /** 거부한 이유는 알리지 않는다. */
    private void assertRefused(String token) throws Exception {
        mockMvc.perform(get("/api/profile/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("U003"));
    }

    private String sessionId(String loginId) {
        return jdbc.queryForObject(
            "SELECT session_id FROM login_sessions WHERE login_id = ?", String.class, loginId);
    }

    private Claims claims(String token) {
        return Jwts.parserBuilder().setSigningKey(key).build().parseClaimsJws(token).getBody();
    }

    private String signed(Map<String, Object> claims, Map<String, Object> changes) {
        Map<String, Object> changed = new HashMap<>(claims);
        changed.putAll(changes);
        return Jwts.builder().setClaims(changed).signWith(key, SignatureAlgorithm.HS512).compact();
    }
}
