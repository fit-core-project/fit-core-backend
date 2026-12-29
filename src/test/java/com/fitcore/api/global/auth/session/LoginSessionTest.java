package com.fitcore.api.global.auth.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import jakarta.servlet.http.Cookie;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.jwt.OAuth2SuccessHandler;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.auth.proof.LoginProofStore;

/** 실제 필터와 DB 를 거친다. 시간은 저장된 시각을 과거로 옮겨 흘려보낸다. 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = {
    "app.frontend-url=https://fit.example.test/",
    "CORS_ALLOWED_ORIGINS=https://fit.example.test,https://other.example.test"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class LoginSessionTest {
    private static final String API = "/api/v1/auth/session";
    private static final String COOKIE = "__Host-fitcore_session";
    private static final String ORIGIN = "https://fit.example.test";

    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserRepository users;
    @Autowired
    private WebApplicationContext context;
    @Autowired
    private OAuth2SuccessHandler loginHandler;
    @Autowired
    private LoginProofStore loginProofs;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Value("${jwt.secret}")
    private String secret;

    private final ObjectMapper json = new ObjectMapper();
    private String userId;
    private String socialId;

    /** @param credential 응답이 설정한 쿠키 값. 없으면 null */
    private record Reply(int status, String code, String accessToken, long expiresIn, String sessionExpiresAt,
        String credential, String setCookie, String body) {
    }

    @BeforeEach
    void signUp() {
        userId = newUser();
        socialId = newSocial(userId);
    }

    // ---------------------------------------------------------------- 교환

    @Test
    void theLoginRedirectCodeBecomesASessionWhoseCredentialIsOnlyInTheCookie() throws Exception {
        Instant before = Instant.now().truncatedTo(ChronoUnit.SECONDS); // 토큰의 iat 는 초 단위다.
        Reply session = exchange(login(), null);

        assertThat(session.status()).isEqualTo(200);
        assertThat(session.credential()).matches("[A-Za-z0-9_-]{64}");
        assertThat(session.setCookie()).startsWith(COOKIE + "=" + session.credential() + "; Path=/; Max-Age=")
            .contains("; Secure", "; HttpOnly", "; SameSite=Lax").doesNotContain("Domain");
        assertThat(maxAge(session)).isBetween(Duration.ofDays(30).toSeconds() - 60, Duration.ofDays(30).toSeconds());
        assertThat(session.expiresIn()).isEqualTo(3600);
        Instant loginAt = Instant.ofEpochSecond(claims(session.accessToken()).get("auth_time", Long.class));
        assertThat(loginAt).isBetween(before, Instant.now());
        assertThat(Instant.parse(session.sessionExpiresAt())).isEqualTo(loginAt.plus(30, ChronoUnit.DAYS));

        // 본문과 DB 어디에도 갱신 값이 없다.
        assertThat(json.readTree(session.body()).fieldNames()).toIterable()
            .containsExactlyInAnyOrder("accessToken", "expiresIn", "sessionExpiresAt");
        assertThat(session.body()).doesNotContain(session.credential());
        assertThat(jdbc.queryForMap("SELECT * FROM login_sessions WHERE user_id = ?", userId).toString())
            .doesNotContain(session.credential());
        assertThat(profile(session.accessToken())).isEqualTo(200);
    }

    @Test
    void oneLoginMakesOneSessionEvenAfterLogout() throws Exception {
        String login = login();
        List<Reply> both = inParallel(Collections.nCopies(2, () -> exchange(login, null)));
        assertThat(both).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        assertThat(both).extracting(Reply::code).containsOnlyOnce("LOGIN_PROOF_USED");
        String credential = both.stream().filter(reply -> reply.status() == 200).findFirst().orElseThrow().credential();

        Reply replayed = exchange(login, credential);
        assertThat(replayed.code()).isEqualTo("LOGIN_PROOF_USED");
        assertThat(replayed.setCookie()).isNull();
        assertThat(refresh(credential).status()).isEqualTo(200); // 다시 보낸 교환이 로그아웃시키지 않는다.

        assertThat(call("/logout", null, credential).status()).isEqualTo(204);
        assertThat(exchange(login, null).code()).isEqualTo("LOGIN_PROOF_USED");
        assertThat(sessions()).isEqualTo(1);
    }

    /** 코드 저장소가 같은 로그인을 두 번 내주더라도 DB 의 유일 제약이 세션을 하나만 만든다. */
    @Test
    void twoCodesForTheSameLoginStillMakeOneSession() throws Exception {
        String loginJwt = loginJwt();
        assertThat(exchange(loginProofs.issue(loginJwt), null).status()).isEqualTo(200);

        assertThat(exchange(loginProofs.issue(loginJwt), null).code()).isEqualTo("LOGIN_PROOF_USED");
        assertThat(sessions()).isEqualTo(1);
    }

    /** 다른 API 에서 받아 주는 토큰이라도 그대로는 긴 세션으로 바꿀 수 없다. 주소를 다르게 적어도 같다. */
    @Test
    void noAccessTokenCanBeExchangedWithoutACode() throws Exception {
        String renewed = exchange(login(), null).accessToken();
        for (String token : List.of(loginJwt(), renewed)) {
            assertThat(profile(token)).isEqualTo(200);
            assertThat(exchange(token, null).code()).isEqualTo("LOGIN_PROOF_INVALID");
            for (String path : List.of("/%65xchange", "/exchange/", "/exchange;a=b", "//exchange", "/./exchange",
                "/Exchange", "/exchange?code=" + token)) {
                MockHttpServletResponse response = mockMvc.perform(post(URI.create(API + path))
                    .header("Origin", ORIGIN).header("Authorization", "Bearer " + token)).andReturn().getResponse();
                assertThat(response.getStatus()).as(path).isBetween(400, 499);
                assertThat(response.getHeader("Set-Cookie")).as(path).isNull();
            }
        }
        assertThat(sessions()).isEqualTo(1);
    }

    /** 필터가 빠지거나 경로를 놓쳐도 컨트롤러가 막는다. 여기서는 Spring Security 필터만 거친다. */
    @Test
    void theControllerRefusesALoginThatDidNotPassTheProofFilter() throws Exception {
        String loginJwt = loginJwt();
        MockMvc withoutProofFilter = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();

        MockHttpServletResponse response = withoutProofFilter.perform(
            request("/exchange", loginJwt, null).header("Origin", ORIGIN)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(json.readTree(response.getContentAsString()).path("code").asText()).isEqualTo("LOGIN_PROOF_INVALID");
        assertThat(response.getHeader("Set-Cookie")).isNull();
        assertThat(sessions()).isZero();

        // 같은 토큰을 코드로 받으면 교환된다. 위에서 거부한 이유는 코드가 없다는 것뿐이다.
        assertThat(exchange(loginProofs.issue(loginJwt), null).status()).isEqualTo(200);
    }

    /** 로그인하지 않은 세션 요청은 JSON 오류를 받는다. 다른 API 는 예전처럼 본문이 없는 401 이다. */
    @Test
    void anonymousRequestsGetAnErrorCode() throws Exception {
        for (String unknown : new String[] {null, "", "x".repeat(43)}) {
            Reply reply = exchange(unknown, null);
            assertThat(reply.status()).isEqualTo(401);
            assertThat(reply.code()).isEqualTo("LOGIN_PROOF_INVALID");
        }
        Reply refresh = refresh(null);
        assertThat(refresh.status()).isEqualTo(401);
        assertThat(refresh.code()).isEqualTo("SESSION_INVALID");
        assertThat(call("/logout", null, null).status()).isEqualTo(204);

        String expired = signed(Instant.now(), socialId).setExpiration(Date.from(Instant.now().minusSeconds(1))).compact();
        for (String authorization : new String[] {null, "Bearer not-a-jwt", "Bearer " + expired}) {
            MockHttpServletRequestBuilder request = get("/api/profile/me");
            if (authorization != null) {
                request.header("Authorization", authorization);
            }
            MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentAsString()).isEmpty();
        }
    }

    /** 코드가 있어도 로그인 자체가 조건에 맞아야 한다. */
    @Test
    void onlyAFreshLoginCanBeExchanged() throws Exception {
        Instant now = Instant.now();
        String renewed = exchange(login(), null).accessToken();
        for (String token : List.of(
            renewed,
            signed(now.minusSeconds(310), socialId).setId(UUID.randomUUID().toString()).compact(), // 5분이 지났다.
            signed(now, null).setId(UUID.randomUUID().toString()).compact(), // 어느 소셜 로그인인지 모른다.
            signed(now, socialId).compact())) { // 배포 전에 받았다.
            assertThat(profile(token)).isEqualTo(200);
            assertThat(exchange(loginProofs.issue(token), null).code()).isEqualTo("LOGIN_PROOF_INVALID");
        }
        assertThat(sessions()).isEqualTo(1);
    }

    @Test
    void aNewLoginEndsTheSessionItReplaces() throws Exception {
        Reply old = exchange(login(), null);
        Reply renewed = exchange(login(), old.credential());

        assertThat(profile(old.accessToken())).isEqualTo(401);
        assertThat(profile(renewed.accessToken())).isEqualTo(200);
        assertThat(refresh(old.credential()).code()).isEqualTo("SESSION_INVALID");
        assertThat(refresh(renewed.credential()).status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- 갱신

    @Test
    void parallelTabsRotateOnceAndAllKeepWorking() throws Exception {
        String first = exchange(login(), null).credential();
        elapse(Duration.ofHours(1));

        List<Reply> tabs = inParallel(Collections.nCopies(8, () -> refresh(first)));
        assertThat(tabs).extracting(Reply::status).containsOnly(200);
        List<String> credentials = tabs.stream().map(Reply::credential).distinct().toList();
        assertThat(credentials).hasSize(1).doesNotContain(first);
        String second = credentials.getFirst();

        assertThat(refresh(first).credential()).isEqualTo(second); // 응답을 잃고 바로 다시 보낸 요청
        assertThat(refresh(second).credential()).isEqualTo(second); // 60초 안에는 두 번 바꾸지 않는다.
        elapse(Duration.ofHours(1));
        Reply next = refresh(second);
        assertThat(next.status()).isEqualTo(200);
        assertThat(next.credential()).isNotIn(first, second);
        assertThat(profile(next.accessToken())).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void anOldCredentialEndsTheWholeSessionForGood(int generations) throws Exception {
        String stolen = exchange(login(), null).credential();
        String current = stolen;
        String accessToken = null;
        for (int i = 0; i < generations; i++) {
            elapse(Duration.ofHours(1));
            Reply renewed = refresh(current);
            current = renewed.credential();
            accessToken = renewed.accessToken();
        }
        assertThat(profile(accessToken)).isEqualTo(200);
        elapse(Duration.ofSeconds(61));

        Reply reused = refresh(stolen);
        assertThat(reused.status()).isEqualTo(401);
        assertThat(reused.code()).isEqualTo("SESSION_INVALID");
        assertThat(reused.setCookie()).isNull(); // 다른 탭이 방금 받은 쿠키를 지우지 않는다.
        assertThat(revoked()).isTrue();
        assertThat(refresh(current).code()).isEqualTo("SESSION_INVALID");
        assertThat(profile(accessToken)).isEqualTo(401);
    }

    @Test
    void refreshingNeverMovesTheEndOrOutlivesIt() throws Exception {
        String credential = exchange(login(), null).credential();
        elapse(Duration.ofDays(30).minusMinutes(10));
        LocalDateTime end = expiresAt();

        Reply last = refresh(credential);
        assertThat(last.status()).isEqualTo(200);
        assertThat(expiresAt()).isEqualTo(end);
        assertThat(last.expiresIn()).isBetween(500L, 600L);
        assertThat(claims(last.accessToken()).getExpiration().toInstant()).isEqualTo(end.toInstant(ZoneOffset.UTC));
        assertThat(maxAge(last)).isBetween(500L, 600L);

        elapse(Duration.ofMinutes(10));
        assertThat(refresh(last.credential()).code()).isEqualTo("SESSION_INVALID");
    }

    /** 갱신은 다시 로그인한 것이 아니다. 5분 안에 로그인해야 하는 일을 갱신으로 열 수 없다. */
    @Test
    void aRenewedTokenKeepsTheLoginTimeAndTheLoginEpoch() throws Exception {
        Reply session = exchange(login(), null);
        assertThat(startLink(session.accessToken())).startsWith("200");
        elapse(Duration.ofMinutes(6));
        jdbc.update("UPDATE user_profiles SET access_epoch = 3 WHERE user_id = ?", userId); // 로그인은 유지되는 변경

        Reply renewed = refresh(session.credential());
        assertThat(renewed.status()).isEqualTo(200);
        assertThat(startLink(renewed.accessToken())).startsWith("403").contains("REAUTH_REQUIRED");
        assertThat(claims(renewed.accessToken()).get("aep", Integer.class)).isZero();
        assertThat(claims(renewed.accessToken()).getId()).isNull();
    }

    // ---------------------------------------------------------------- 계정 변경

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "RESTORED", "ROLE", "UNLINKED", "MOVED", "SANDBOX", "WITHDRAWN"})
    void aChangedAccountCannotRefreshAndNeverComesBack(String change) throws Exception {
        Reply session = exchange(login(), null);
        String epoch = "UPDATE user_profiles SET min_token_epoch = access_epoch + 1, access_epoch = access_epoch + 1";
        switch (change) {
            case "SUSPENDED" -> jdbc.update(epoch + ", status = 'BANNED' WHERE user_id = ?", userId);
            case "RESTORED" -> {
                jdbc.update(epoch + ", status = 'BANNED' WHERE user_id = ?", userId);
                jdbc.update(epoch + ", status = 'ACTIVE' WHERE user_id = ?", userId);
            }
            case "ROLE" -> jdbc.update(epoch + ", account_role = 'TRAINER' WHERE user_id = ?", userId);
            case "UNLINKED" -> jdbc.update("DELETE FROM social_accounts WHERE id = ?", socialId);
            case "MOVED" -> jdbc.update("UPDATE social_accounts SET user_id = ? WHERE id = ?", newUser(), socialId);
            case "SANDBOX" -> jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = 'MEMBER_1'"
                + " WHERE user_id = ?", UUID.randomUUID().toString(), userId);
            default -> assertThat(mockMvc.perform(delete("/api/profile/me")
                .header("Authorization", "Bearer " + session.accessToken())).andReturn().getResponse().getStatus())
                .isBetween(200, 204);
        }

        assertThat(refresh(session.credential()).code()).isEqualTo("SESSION_INVALID");
        assertThat(revoked()).isTrue();
        assertThat(profile(session.accessToken())).isEqualTo(401);
        if (change.equals("WITHDRAWN")) {
            purger.purgeUser(userId, LocalDateTime.now().plusDays(1));
            assertThat(sessions()).isZero();
        }
    }

    @Test
    void theSandboxHeaderCannotMakeASession() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request("/exchange", login(), null)
            .header("Origin", ORIGIN).header(SandboxFilter.HEADER, "MEMBER_1")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(sessions()).isZero();
    }

    // ---------------------------------------------------------------- 로그아웃과 Origin

    @Test
    void logoutRevokesDeletesTheCookieAndAlwaysSucceeds() throws Exception {
        String credential = exchange(login(), null).credential();

        for (String cookie : new String[] {credential, credential, null, "", "x".repeat(64), "bad value"}) {
            Reply reply = call("/logout", null, cookie);
            assertThat(reply.status()).isEqualTo(204);
            assertThat(reply.setCookie()).startsWith(COOKIE + "=; Path=/; Max-Age=0;")
                .contains("; Secure", "; HttpOnly", "; SameSite=Lax");
        }
        assertThat(revoked()).isTrue();
        assertThat(refresh(credential).code()).isEqualTo("SESSION_INVALID");
        for (String cookie : new String[] {null, "", "x".repeat(64), "bad value"}) {
            assertThat(refresh(cookie).code()).isEqualTo("SESSION_INVALID");
        }
    }

    /** 로그인 리다이렉트의 코드부터 로그아웃까지. 이미 받은 토큰도 만료를 기다리지 않고 거부한다. */
    @Test
    void logoutEndsEveryAccessTokenOfTheLoginAtOnce() throws Exception {
        Reply first = exchange(login(), null);
        Reply second = refresh(first.credential());
        Reply otherDevice = exchange(login(), null);
        for (Reply reply : List.of(first, second, otherDevice)) {
            assertThat(profile(reply.accessToken())).isEqualTo(200);
        }

        assertThat(call("/logout", null, second.credential()).status()).isEqualTo(204);

        for (Reply reply : List.of(first, second)) {
            assertThat(claims(reply.accessToken()).getExpiration()).isAfter(Date.from(Instant.now().plusSeconds(3000)));
            assertThat(profile(reply.accessToken())).isEqualTo(401);
        }
        assertThat(profile(otherDevice.accessToken())).isEqualTo(200);

        // 끝난 토큰을 함께 보내면 쿠키를 보기 전에 거부한다. 그래서 두 요청에는 Authorization 을 보내지 않는다.
        for (String path : List.of("/refresh", "/logout")) {
            Reply reply = call(path, first.accessToken(), otherDevice.credential());
            assertThat(reply.status()).isEqualTo(401);
            assertThat(reply.code()).isEqualTo("U003");
            assertThat(reply.setCookie()).isNull();
        }
        assertThat(refresh(otherDevice.credential()).status()).isEqualTo(200);
    }

    @Test
    void onlyTheConfiguredFrontendOriginIsAccepted() throws Exception {
        String login = login();
        String credential = exchange(login(), null).credential();
        for (String[] origins : new String[][] {
            {}, {"null"}, {"https://evil.example.test"}, {"https://other.example.test"}, {ORIGIN + "/"},
            {"http://fit.example.test"}, {ORIGIN + ".evil.test"}, {ORIGIN, "https://evil.example.test"}}) {
            for (String path : List.of("/exchange", "/refresh", "/logout")) {
                MockHttpServletRequestBuilder request =
                    request(path, path.equals("/exchange") ? login : null, credential);
                if (origins.length > 0) {
                    request.header("Origin", (Object[]) origins);
                }
                MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
                assertThat(response.getStatus()).as(path + List.of(origins)).isEqualTo(403);
                assertThat(response.getHeader("Set-Cookie")).isNull();
            }
        }
        assertThat(revoked()).isFalse();
        assertThat(exchange(login, null).status()).isEqualTo(200); // 거부한 요청은 로그인을 쓰지 않는다.
    }

    @Test
    void noCredentialOrTokenIsLogged(CapturedOutput output) throws Exception {
        String login = login();
        Reply session = exchange(login, null);
        exchange(login, null);
        elapse(Duration.ofHours(1));
        Reply renewed = refresh(session.credential());
        elapse(Duration.ofHours(1));
        refresh(session.credential());

        String loginId = jdbc.queryForObject(
            "SELECT login_id FROM login_sessions WHERE user_id = ?", String.class, userId);
        assertThat(output.getAll()).contains("reason=credential_reused")
            .doesNotContain(login, session.accessToken(), session.credential(),
                renewed.accessToken(), renewed.credential(), loginId, userId);
    }

    // ---------------------------------------------------------------- helpers

    /** 소셜 로그인이 끝난 뒤 실제 처리기가 프론트 주소의 # 뒤에 실어 보내는 일회용 코드. 주소에 토큰은 없다. */
    private String login() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        loginHandler.onAuthenticationSuccess(new MockHttpServletRequest(), response, socialLogin());
        URI redirect = URI.create(response.getRedirectedUrl());
        assertThat(redirect.getQuery()).isNull();
        assertThat(redirect.getFragment()).matches("code=[A-Za-z0-9_-]{43}");
        return redirect.getFragment().substring("code=".length());
    }

    /** 처리기가 서버에만 두는 로그인 토큰. */
    private String loginJwt() {
        return tokens.createToken(socialLogin(), null);
    }

    private Authentication socialLogin() {
        PrincipalDetails principal = new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), socialId);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }

    private Reply exchange(String code, String credential) throws Exception {
        return call("/exchange", code, credential);
    }

    private Reply refresh(String credential) throws Exception {
        return call("/refresh", null, credential);
    }

    private Reply call(String path, String token, String credential) throws Exception {
        MockHttpServletResponse response =
            mockMvc.perform(request(path, token, credential).header("Origin", ORIGIN)).andReturn().getResponse();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        String body = response.getContentAsString();
        JsonNode parsed = json.readTree(body.isEmpty() ? "{}" : body);
        Cookie cookie = response.getCookie(COOKIE);
        return new Reply(response.getStatus(), parsed.path("code").asText(null), parsed.path("accessToken").asText(null),
            parsed.path("expiresIn").asLong(), parsed.path("sessionExpiresAt").asText(null),
            cookie == null ? null : cookie.getValue(), response.getHeader("Set-Cookie"), body);
    }

    private static MockHttpServletRequestBuilder request(String path, String token, String credential) {
        MockHttpServletRequestBuilder request = post(API + path);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return credential == null ? request : request.cookie(new Cookie(COOKIE, credential));
    }

    private int profile(String token) throws Exception {
        return mockMvc.perform(get("/api/profile/me").header("Authorization", "Bearer " + token))
            .andReturn().getResponse().getStatus();
    }

    private String startLink(String token) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/api/v1/auth/owner-link/kakao/start")
            .header("Authorization", "Bearer " + token)).andReturn().getResponse();
        return response.getStatus() + response.getContentAsString();
    }

    /** 이 사용자의 세션에 시간이 흐른 것처럼 저장된 시각을 모두 과거로 옮긴다. */
    private void elapse(Duration time) {
        jdbc.query("SELECT session_id, login_at, expires_at, rotated_at FROM login_sessions WHERE user_id = ?",
            (rs, row) -> new Object[] {
                rs.getObject(2, LocalDateTime.class).minus(time), rs.getObject(3, LocalDateTime.class).minus(time),
                rs.getObject(4, LocalDateTime.class).minus(time), rs.getString(1)}, userId)
            .forEach(row -> jdbc.update("UPDATE login_sessions SET login_at = ?, expires_at = ?, rotated_at = ?"
                + " WHERE session_id = ?", row));
    }

    private boolean revoked() {
        return jdbc.queryForList("SELECT revoked_at FROM login_sessions WHERE user_id = ?", LocalDateTime.class, userId)
            .stream().allMatch(time -> time != null);
    }

    private int sessions() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM login_sessions WHERE user_id = ?", Integer.class, userId);
    }

    private LocalDateTime expiresAt() {
        return jdbc.queryForObject(
            "SELECT expires_at FROM login_sessions WHERE user_id = ?", LocalDateTime.class, userId);
    }

    private static long maxAge(Reply reply) {
        return Long.parseLong(reply.setCookie().replaceFirst(".*; Max-Age=(\\d+);.*", "$1"));
    }

    private Key key() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    private Claims claims(String token) {
        return Jwts.parserBuilder().setSigningKey(key()).build().parseClaimsJws(token).getBody();
    }

    private JwtBuilder signed(Instant issuedAt, String social) {
        return Jwts.builder().setSubject(users.findById(userId).orElseThrow().getEmail())
            .claim("uid", userId).claim("sid", social)
            .setIssuedAt(Date.from(issuedAt)).setExpiration(Date.from(Instant.now().plusSeconds(600)))
            .signWith(key(), SignatureAlgorithm.HS512);
    }

    private String newUser() {
        return users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").name("synthetic").build()).getUserId();
    }

    private String newSocial(String owner) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'google', ?)",
            id, owner, "S-" + UUID.randomUUID());
        return id;
    }

    private static <T> List<T> inParallel(List<Callable<T>> actions) throws Exception {
        CyclicBarrier start = new CyclicBarrier(actions.size());
        ExecutorService pool = Executors.newFixedThreadPool(actions.size());
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> action : actions) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
