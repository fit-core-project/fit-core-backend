package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 로그인 없이 부를 수 있는 범위와, 그 요청의 한도를 세는 주소를 실제 필터와 Tomcat 으로 확인한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "app.frontend-url=" + EmailAuthTestSupport.FRONTEND, "CORS_ALLOWED_ORIGINS=" + EmailAuthTestSupport.FRONTEND,
    "fit.trainer.enabled=true"})
class EmailAuthSecurityTest extends EmailAuthTestSupport {
    private static final String STATUS = API + "/status";
    private static final String INVITATIONS = "/api/v1/invitations";
    private static final String PREVIEW = INVITATIONS + "/preview";

    /** 로그인 없이 부를 수 있는 /api 전부. 여기에 더하려면 로그인 없이 열어도 되는지 먼저 확인해야 한다. */
    private static final Set<String> PUBLIC = Set.of(
        "GET /api/health", "GET /api/ai/health",
        "GET " + STATUS, "POST " + PREVIEW,
        "POST /api/v1/auth/owner-link/open",
        "POST /api/v1/auth/session/refresh", "POST /api/v1/auth/session/logout",
        "POST " + API + "/signup/start", "POST " + API + "/signup/complete", "POST " + API + "/login",
        "POST " + API + "/password/forgot", "POST " + API + "/password/reset",
        "POST " + API + "/social-signup/{provider}/start", "POST " + API + "/social-signup/open");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;
    @Autowired
    private BlockingQueue<Seen> seen;
    @LocalServerPort
    private int port;

    /** 모든 필터를 지난 요청이 말하는 연결 주소와, 한도를 세는 주소. */
    record Seen(String peer, String client) {
    }

    @TestConfiguration
    static class Recorder {
        @Bean
        BlockingQueue<Seen> seen() {
            return new LinkedBlockingQueue<>();
        }

        @Bean
        Filter addressRecorder(BlockingQueue<Seen> seen) {
            return (request, response, chain) -> {
                seen.add(new Seen(
                    request.getRemoteAddr(), EmailAuthController.client((HttpServletRequest) request)));
                chain.doFilter(request, response);
            };
        }
    }

    // ---------------------------------------------------------------- 한도를 세는 주소

    @Test
    void headersSentToTheRealServerNeverReplaceTheConnection() throws Exception {
        seen.clear();
        try (HttpClient browser = HttpClient.newHttpClient()) {
            HttpRequest forged = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + STATUS))
                .version(HttpClient.Version.HTTP_1_1)
                .header("X-Forwarded-For", "198.51.100.1").header("X-Forwarded-For", "198.51.100.2, 203.0.113.7")
                .header("Forwarded", "for=198.51.100.3").header("X-Real-IP", "198.51.100.4")
                .header("Proxy-Client-IP", "198.51.100.5").build();
            assertThat(browser.send(forged, BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }
        assertThat(seen.poll(10, TimeUnit.SECONDS)).isEqualTo(new Seen("127.0.0.1", "203.0.113.7"));
    }

    @Test
    void forgedValuesBeforeTheProxysOwnDoNotAvoidTheLoginLimit() throws Exception {
        String email = newEmail();
        for (int i = 0; i < 10; i++) {
            assertThat(send(wrongLogin(email).header("X-Forwarded-For", "198.51.100." + i, "198.51.100.1" + i)
                .header("Proxy-Client-IP", "192.0.2." + i), null).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        }
        assertThat(send(wrongLogin(email).header("X-Forwarded-For", "198.51.100.99"), null).outcome())
            .isEqualTo("429 RATE_LIMITED");

        client = UUID.randomUUID().toString(); //프록시가 다른 주소를 적으면 다른 사람이다.
        assertThat(send(wrongLogin(email), null).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
    }

    @Test
    void aConnectionThatSkipsTheProxyIsLimitedByItsOwnAddress() throws Exception {
        String email = newEmail();
        for (int i = 0; i < 11; i++) {
            MockHttpServletRequestBuilder direct = wrongLogin(email)
                .header("X-Forwarded-For", "198.51.100." + i).with(from("192.0.2.77"));
            assertThat(mockMvc.perform(direct).andReturn().getResponse().getStatus()).isEqualTo(i < 10 ? 401 : 429);
        }
        assertThat(mockMvc.perform(wrongLogin(email).with(from("192.0.2.78"))).andReturn().getResponse().getStatus())
            .isEqualTo(401);
    }

    // ---------------------------------------------------------------- 로그인 없이 부를 수 있는 범위

    @Test
    void mailReadinessAndTheInvitationPreviewAnswerWithoutALogin() throws Exception {
        Reply mail = send(get(STATUS), null);
        assertThat(mail.outcome()).isEqualTo("200");
        assertThat(mail.body().properties()).singleElement()
            .satisfies(field -> assertThat(field.getKey()).isEqualTo("available"));

        // 초대 모듈의 답이 왔다. 필터가 끊었다면 401 이다.
        Reply preview = send(json(post(PREVIEW), Map.of("code", "synthetic-unknown-code")), null);
        assertThat(preview.outcome()).isEqualTo("404 INVITATION_INVALID");
        assertThat(preview.raw().getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void everyOtherApiNeedsALogin() throws Exception {
        Set<String> mapped = new TreeSet<>();
        for (var info : mappings.getHandlerMethods().keySet()) {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String path : info.getPatternValues()) {
                for (RequestMethod method : methods.isEmpty() ? Set.of(RequestMethod.values()) : methods) {
                    if (path.startsWith("/api/")) {
                        mapped.add(method + " " + path);
                    }
                }
            }
        }
        assertThat(mapped).containsAll(PUBLIC).contains(
            "POST " + INVITATIONS, "GET " + INVITATIONS, "DELETE " + INVITATIONS + "/{invitationId}",
            "POST " + INVITATIONS + "/claim", "GET " + INVITATIONS + "/pending",
            "POST " + INVITATIONS + "/{invitationId}/accept", "POST " + INVITATIONS + "/application-qr",
            "POST /api/trainer/members/applications", "POST /api/trainer/members/{applicationId}/approve",
            "POST /api/trainer/relationships/transfers", "POST /api/trainer/invites/preview",
            "POST /api/trainer/invites/accept", "POST " + API + "/link/start");

        Set<String> open = new TreeSet<>();
        for (String route : mapped) {
            if (!PUBLIC.contains(route) && anonymous(route) != 401) {
                open.add(route);
            }
        }
        assertThat(open).as("answered without a login").isEmpty();
    }

    @Test
    void onlyTheExactMethodAndPathAreOpen() throws Exception {
        for (String route : List.of("GET " + PREVIEW, "PUT " + PREVIEW, "DELETE " + PREVIEW, "POST " + PREVIEW + "/x",
            "POST " + PREVIEW + "/", "POST " + STATUS, "DELETE " + STATUS, "GET " + STATUS + "/x", "GET " + API)) {
            assertThat(anonymous(route)).as(route).isEqualTo(401);
        }
    }

    // ---------------------------------------------------------------- CORS

    @Test
    void theConfiguredOriginMaySendAnIdempotencyKeyAndNoOtherMay() throws Exception {
        for (String path : List.of(INVITATIONS + "/claim", PREVIEW, "/api/trainer/relationships/transfers")) {
            MockHttpServletResponse allowed = preflight(path, FRONTEND, "authorization,content-type,idempotency-key");
            assertThat(allowed.getStatus()).as(path).isEqualTo(200);
            assertThat(allowed.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(FRONTEND);
            assertThat(allowed.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS)).containsIgnoringCase("Idempotency-Key");

            MockHttpServletResponse other = preflight(path, "https://other.example.test", "idempotency-key");
            assertThat(other.getStatus()).as(path).isEqualTo(403);
            assertThat(other.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
        }
        // 주소 헤더는 프록시만 적는다. 브라우저 화면에서는 보낼 수 없다.
        MockHttpServletResponse address = preflight(PREVIEW, FRONTEND, "x-forwarded-for");
        assertThat(address.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS)).isNull();
    }

    // ---------------------------------------------------------------- helpers

    private MockHttpServletResponse preflight(String path, String origin, String headers) throws Exception {
        return mockMvc.perform(options(path).header(HttpHeaders.ORIGIN, origin)
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, headers)).andReturn().getResponse();
    }

    /**
     * 우리 화면에서 로그인 없이 부른 것과 같다. Origin 이 없으면 세션 교환은 로그인을 보기 전에 403 으로 끊는다.
     *
     * @param route "메서드 경로"
     */
    private int anonymous(String route) throws Exception {
        String[] parts = route.split(" ", 2);
        String path = parts[1].replaceAll("\\{[^}]+}", "1");
        return mockMvc.perform(request(HttpMethod.valueOf(parts[0]), URI.create(path))
            .header(HttpHeaders.ORIGIN, FRONTEND)).andReturn().getResponse().getStatus();
    }

    private MockHttpServletRequestBuilder wrongLogin(String email) throws Exception {
        return json(post(API + "/login"), Map.of("email", email, "password", "wrong password"));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Map<String, ?> body)
        throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    private static RequestPostProcessor from(String peer) {
        return request -> {
            request.setRemoteAddr(peer);
            return request;
        };
    }
}
