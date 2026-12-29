package com.fitcore.api.global.auth.proof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.client.RestOperations;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.email.SocialSignupSession;
import com.fitcore.api.global.auth.email.SocialSignups;
import com.fitcore.api.infrastructure.oauth.OAuthLinkSession;
import com.fitcore.api.infrastructure.oauth.service.CustomOAuth2UserService;

/**
 * 소셜 로그인부터 세션 교환 직전까지를 실제 필터로 확인한다. 소셜 제공자로 나가는 두 호출만 대체하고, 교환 컨트롤러 자리에는
 * 여기까지 온 요청을 기록하는 처리기를 둔다. 실제 컨트롤러가 있어도 이 처리기가 먼저 받는다.
 * 주소 해석, chunked 본문, 오류 재디스패치는 MockMvc 와 다르므로 테스트 안에서 띄운 실제 Tomcat 으로 확인한다.
 */
@SpringBootTest(properties = "CORS_ALLOWED_ORIGINS=http://localhost:3000",
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class LoginProofFlowTest {
    private static final String FRONTEND = "http://localhost:3000";
    private static final AtomicLong KAKAO_ID = new AtomicLong(System.nanoTime());

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private LoginProofStore proofs;
    @Autowired
    private CustomOAuth2UserService userService;
    @Autowired
    private LoggingSystem logging;
    @Autowired
    private Exchange exchange;
    @Autowired
    private SocialSignups signups;
    /** 이 테스트가 볼 것은 가입 다음 단계라 초대는 무엇이든 받아 준다. */
    @TestBean(name = "signupInvitation")
    private Object invitation;
    @LocalServerPort
    private int port;
    @Value("${jwt.secret}")
    private String jwtSecret;

    private final ObjectMapper json = new ObjectMapper();

    /** 교환 처리기에 도착한 요청. */
    record Arrival(boolean proven, String authorization, PrincipalDetails login) {
        String jwt() {
            return authorization.substring("Bearer ".length());
        }
    }

    public static class AnyInvitation {
        public void claim(String code, String userId) {
        }
    }

    static Object invitation() {
        return new AnyInvitation();
    }

    static class Exchange implements HttpRequestHandler {
        private final List<Arrival> arrivals = new ArrayList<>();
        private boolean failing;

        @Override
        public void handleRequest(HttpServletRequest request, HttpServletResponse response) throws IOException {
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            arrivals.add(new Arrival(LoginProofFilter.isProven(request), request.getHeader("authorization"),
                (PrincipalDetails) authentication.getPrincipal()));
            if (failing) {
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            }
        }
    }

    @TestConfiguration
    static class Synthetic {
        @Bean
        Exchange exchange() {
            return new Exchange();
        }

        @Bean
        SimpleUrlHandlerMapping exchangeMapping(Exchange exchange) {
            return new SimpleUrlHandlerMapping(Map.of(LoginProofFilter.PATH, exchange), Ordered.HIGHEST_PRECEDENCE);
        }

        @Bean
        OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenClient() {
            return grant -> OAuth2AccessTokenResponse.withToken("synthetic")
                .tokenType(OAuth2AccessToken.TokenType.BEARER).expiresIn(60).build();
        }
    }

    @BeforeEach
    void replaceTheProviderProfile() {
        RestOperations kakao = mock(RestOperations.class);
        when(kakao.exchange(any(RequestEntity.class), any(ParameterizedTypeReference.class))).thenAnswer(call -> {
            long id = KAKAO_ID.incrementAndGet();
            return ResponseEntity.ok(Map.of("id", id, "properties", Map.of("nickname", "synthetic"),
                "kakao_account", Map.of("email", id + "@fitcore.test")));
        });
        AopTestUtils.<CustomOAuth2UserService>getUltimateTargetObject(userService).setRestOperations(kakao);
    }

    @AfterEach
    void reset() {
        exchange.arrivals.clear();
        exchange.failing = false;
        setClock(Clock.systemUTC());
    }

    // ---------------------------------------------------------------- 소셜 로그인 → 코드 → 로그인

    @Test
    void socialLoginGivesOnlyACodeThatBecomesTheLoginOnce() throws Exception {
        String location = socialLogin(null);
        assertThat(location).matches("http://localhost:3000/oauth2/redirect#code=[A-Za-z0-9_-]{43}");
        String code = code(location);

        assertThat(status(exchangeWith(code))).isEqualTo("200");

        Arrival arrival = exchange.arrivals.getFirst();
        assertThat(arrival.proven()).isTrue();
        assertThat(arrival.jwt()).matches("[^.]+\\.[^.]+\\.[^.]+");
        assertThat(arrival.login().getUser().getEmail()).endsWith("@fitcore.test");
        assertThat(arrival.login().getSocialAccountId()).isNotNull();
        assertThat(arrival.login().hasFreshLogin()).isTrue();

        assertThat(status(exchangeWith(code))).isEqualTo("409 LOGIN_PROOF_USED");
        assertThat(exchange.arrivals).hasSize(1);
    }

    @Test
    void anExistingModeStaysInTheQuery() throws Exception {
        String location = socialLogin("link");
        assertThat(location).matches("http://localhost:3000/oauth2/redirect\\?mode=link#code=[A-Za-z0-9_-]{43}");
        assertThat(status(exchangeWith(code(location)))).isEqualTo("200");
    }

    @Test
    void anExpiredCodeIsRefusedEvenIfItWasUsed() throws Exception {
        String unused = code(socialLogin(null));
        String used = code(socialLogin(null));
        assertThat(status(exchangeWith(used))).isEqualTo("200");

        setClock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(2)));

        assertThat(status(exchangeWith(unused))).isEqualTo("401 LOGIN_PROOF_INVALID");
        assertThat(status(exchangeWith(used))).isEqualTo("401 LOGIN_PROOF_INVALID");
        assertThat(exchange.arrivals).hasSize(1);
    }

    @Test
    void anAccountSuspendedAfterTheLoginGetsNoSession() throws Exception {
        String code = code(socialLogin(null));
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE email = ?", KAKAO_ID.get() + "@fitcore.test");

        assertThat(status(exchangeWith(code))).isEqualTo("401 U003");
        assertThat(exchange.arrivals).isEmpty();
    }

    /** 컨테이너는 오류 화면을 원래 요청으로 다시 부른다. 코드를 그대로 두면 5xx 가 401 이나 로그인 화면으로 바뀐다. */
    @Test
    void aFailureAfterTheCodeIsSpentIsStillAServerError() throws Exception {
        exchange.failing = true;
        String code = code(socialLogin(null));

        assertThat(send("exchange", code, BodyPublishers.noBody())).isEqualTo(500);
        assertThat(exchange.arrivals).hasSize(1);
        assertThat(send("exchange", code, BodyPublishers.noBody())).isEqualTo(409);
    }

    // ---------------------------------------------------------------- 코드가 아닌 것

    @Test
    void noAccessTokenOpensASession() throws Exception {
        assertThat(status(exchangeWith(code(socialLogin(null))))).isEqualTo("200");
        Arrival arrival = exchange.arrivals.removeFirst();
        String jwt = arrival.jwt();
        assertThat(status(get("/api/profile/me").header("Authorization", "Bearer " + jwt))).isEqualTo("200");

        Instant now = Instant.now();
        String expired = Jwts.builder().setSubject(arrival.login().getUsername())
            .claim("uid", arrival.login().getUser().getUserId())
            .setIssuedAt(Date.from(now.minusSeconds(7200))).setExpiration(Date.from(now.minusSeconds(3600)))
            .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS512)
            .compact();

        for (String notACode : List.of(jwt, expired, "A".repeat(43), "")) {
            assertThat(status(exchangeWith(notACode))).isEqualTo("401 LOGIN_PROOF_INVALID");
        }
        assertThat(status(post(LoginProofFilter.PATH).header("Origin", FRONTEND))).isEqualTo("401 LOGIN_PROOF_INVALID");
        assertThat(exchange.arrivals).isEmpty();
    }

    /** 다른 표기의 주소와 메서드로도 유효한 액세스 토큰이 교환 처리기에 닿지 못한다. */
    @Test
    void noPathOrMethodVariantLetsAnAccessTokenThrough() throws Exception {
        assertThat(status(exchangeWith(code(socialLogin(null))))).isEqualTo("200");
        String bearer = "Bearer " + exchange.arrivals.removeFirst().jwt();

        String base = "/api/v1/auth/session/";
        for (String path : List.of("exchange", "%65xchange", "%65%78change", "exchange/", "exchange//", "/exchange",
            "exchange;x=1", ";x=1/exchange", "./exchange", "x/../exchange", "%2e/exchange", "exchange%2F", "exchange%00",
            "exchange%20", "Exchange", "EXCHANGE", "exchange.json", "exchange?x=1", "exchange?")) {
            for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT,
                HttpMethod.PATCH, HttpMethod.DELETE, HttpMethod.OPTIONS)) {
                int status = mockMvc.perform(request(method, URI.create(base + path))
                    .header("Origin", FRONTEND).header("Authorization", bearer)).andReturn().getResponse().getStatus();
                assertThat(status).as("%s %s", method, path).isBetween(400, 499);
            }
        }
        assertThat(exchange.arrivals).isEmpty();

        // 같은 주소로 읽히는 표기는 코드로는 똑같이 통과한다.
        assertThat(status(post(URI.create(base + "%65xchange")).header("Origin", FRONTEND)
            .header("Authorization", "Bearer " + code(socialLogin(null))))).isEqualTo("200");
    }

    @Test
    void theRealServerKeepsAccessTokensOutAndAcceptsOnlyAnEmptyBody() throws Exception {
        String code = code(socialLogin(null));
        // 길이를 알리지 않는 본문. 프록시는 빈 본문도 이렇게 보낼 수 있다.
        assertThat(send("exchange", code, BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[1]))))
            .isEqualTo(401);
        assertThat(send("exchange", code, BodyPublishers.ofInputStream(InputStream::nullInputStream))).isEqualTo(200);

        String jwt = exchange.arrivals.removeFirst().jwt();
        for (String path : List.of("exchange", "%65xchange", "exchange/", "/exchange", "exchange;x=1", ";x=1/exchange",
            "./exchange", "x/../exchange", "%2e/exchange", "x/%2e%2e/exchange", "exchange%2F", "exchange%00", "EXCHANGE",
            "exchange?x=1", "exchange?")) {
            assertThat(send(path, jwt, BodyPublishers.noBody())).as(path).isBetween(400, 499);
        }
        assertThat(exchange.arrivals).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "http://localhost:3000/", "http://localhost", "https://localhost:3000",
        "HTTP://LOCALHOST:3000", "http://localhost:3001", "http://localhost:3000.evil.test", "http://evil.test"})
    void anyOtherOriginIsRefusedWithoutSpendingTheCode(String origin) throws Exception {
        String code = code(socialLogin(null));
        String bearer = "Bearer " + code;

        assertThat(status(post(LoginProofFilter.PATH).header("Origin", origin).header("Authorization", bearer)))
            .isEqualTo("403 ORIGIN_NOT_ALLOWED");
        assertThat(status(post(LoginProofFilter.PATH).header("Origin", FRONTEND, origin).header("Authorization", bearer)))
            .isEqualTo("403 ORIGIN_NOT_ALLOWED");
        assertThat(status(post(LoginProofFilter.PATH).header("Authorization", bearer)))
            .isEqualTo("403 ORIGIN_NOT_ALLOWED");
        assertThat(exchange.arrivals).isEmpty();
        assertThat(status(exchangeWith(code))).isEqualTo("200");
    }

    @Test
    void aCodeInAnyOtherPlaceIsRefusedWithoutSpendingIt() throws Exception {
        String code = code(socialLogin(null));
        List<MockHttpServletRequestBuilder> malformed = List.of(
            post(URI.create(LoginProofFilter.PATH + "?code=" + code)).header("Origin", FRONTEND),
            post(URI.create(LoginProofFilter.PATH + "?x=1")).header("Origin", FRONTEND)
                .header("Authorization", "Bearer " + code),
            exchangeWith(code).content("{}"),
            get(LoginProofFilter.PATH).header("Origin", FRONTEND).header("Authorization", "Bearer " + code),
            post(LoginProofFilter.PATH).header("Origin", FRONTEND).header("Authorization", code),
            post(LoginProofFilter.PATH).header("Origin", FRONTEND).header("Authorization", "Basic " + code),
            post(LoginProofFilter.PATH).header("Origin", FRONTEND)
                .header("Authorization", "Bearer " + code, "Bearer " + code));
        for (MockHttpServletRequestBuilder request : malformed) {
            assertThat(status(request)).isEqualTo("401 LOGIN_PROOF_INVALID");
        }
        assertThat(exchange.arrivals).isEmpty();
        assertThat(status(exchangeWith(code))).isEqualTo("200");
    }

    /** 코드는 교환 경로에서만 통한다. */
    @Test
    void aCodeIsNotAnAccessToken() throws Exception {
        String code = code(socialLogin(null));
        assertThat(status(get("/api/profile/me").header("Authorization", "Bearer " + code))).isEqualTo("401");
        assertThat(status(exchangeWith(code))).isEqualTo("200");
    }

    // ---------------------------------------------------------------- 로그

    @Test
    void neitherTheCodeNorTheTokenIsLoggedEvenAtDebugLevel(CapturedOutput output) throws Exception {
        List<String> loggers = List.of("org.springframework.security", "org.springframework.web", "com.fitcore");
        loggers.forEach(name -> logging.setLogLevel(name, LogLevel.DEBUG));
        String code;
        try {
            code = code(socialLogin(null));
            assertThat(status(exchangeWith(code))).isEqualTo("200");
            assertThat(status(exchangeWith(code))).isEqualTo("409 LOGIN_PROOF_USED");
        } finally {
            loggers.forEach(name -> logging.setLogLevel(name, null));
        }
        assertThat(output.getAll()).contains("Securing POST " + LoginProofFilter.PATH) // DEBUG 로그가 실제로 켜졌다.
            .doesNotContain(code, exchange.arrivals.getFirst().jwt());
    }

    /** 인증 요청 → 제공자 콜백 → 프론트로 돌려보내는 주소. */
    private String socialLogin(String mode) throws Exception {
        MockHttpSession session = new MockHttpSession();
        // 매번 처음 온 사람이라 초대 가입으로 시작한다.
        String ticket = signups.issue("kakao", "synthetic");
        SocialSignupSession.start(session, signups.open(ticket).orElseThrow().marker());
        String authorization = mockMvc.perform(get("/oauth2/authorization/kakao").session(session))
            .andReturn().getResponse().getRedirectedUrl();
        String state = UriComponentsBuilder.fromUriString(authorization).build(true).getQueryParams().getFirst("state");
        MockHttpServletRequestBuilder callback = get("/login/oauth2/code/kakao").session(session)
            .param("code", "synthetic-" + UUID.randomUUID()).param("state", state.replace("%3D", "="));
        if (mode != null) {
            callback.requestAttr(OAuthLinkSession.MODE_ATTRIBUTE, mode);
        }
        MockHttpServletResponse response = mockMvc.perform(callback).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(302);
        return response.getRedirectedUrl();
    }

    /** 테스트가 띄운 Tomcat 으로 보내고 상태를 돌려준다. */
    private int send(String path, String credential, BodyPublisher body) throws Exception {
        URI uri = URI.create("http://localhost:" + port + "/api/v1/auth/session/" + path);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                .header("Origin", FRONTEND).header("Authorization", "Bearer " + credential).POST(body).build(),
                BodyHandlers.discarding()).statusCode();
        }
    }

    private static String code(String location) {
        return location.substring(location.indexOf("#code=") + "#code=".length());
    }

    private static MockHttpServletRequestBuilder exchangeWith(String credential) {
        return post(LoginProofFilter.PATH).header("Origin", FRONTEND).header("Authorization", "Bearer " + credential)
            .header("Cookie", "__Host-fitcore_session=synthetic");
    }

    /** "상태" 또는 "상태 오류코드". */
    private String status(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString();
        return response.getStatus() + (response.getStatus() >= 400 && !body.isEmpty()
            ? " " + json.readTree(body).get("code").asText() : "");
    }

    private void setClock(Clock clock) {
        ReflectionTestUtils.setField(proofs, "clock", clock);
    }
}
