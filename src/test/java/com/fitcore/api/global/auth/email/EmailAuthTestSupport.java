package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.mail.TransactionalMail;

/**
 * 실제 필터, 서비스, DB 를 거친다. 메일과 초대 모듈만 대신하므로 밖으로 나가는 것은 없다. 모든 식별자와 비밀번호는 합성 값이다.
 */
@SpringBootTest(properties = {
    "app.frontend-url=" + EmailAuthTestSupport.FRONTEND, "CORS_ALLOWED_ORIGINS=" + EmailAuthTestSupport.FRONTEND})
@AutoConfigureMockMvc
@ActiveProfiles("test")
abstract class EmailAuthTestSupport {
    static final String FRONTEND = "https://fit.example.test";
    static final String API = "/api/v1/auth/email";
    static final String SIGNUP = "/signup/start";
    static final String FORGOT = "/password/forgot";
    static final String LINK = "/link/start";
    static final String PASSWORD = "synthetic password 1";
    static final String NEW_PASSWORD = "synthetic password 2";
    private static final Pattern CODE = Pattern.compile("([2-9A-HJ-NP-Z]{4})-([2-9A-HJ-NP-Z]{4})");

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    UserRepository users;
    @Autowired
    TokenProvider tokens;
    @TestBean
    private TransactionalMail mail;
    /** 초대 모듈이 합쳐진 뒤에도 이 이름의 빈을 대신한다. 그 모듈의 클래스는 알 수 없어 Object 로 둔다. */
    @TestBean(name = "signupInvitation")
    private Object invitation;

    final ObjectMapper json = new ObjectMapper();
    /** 요청 한도가 다른 테스트와 섞이지 않게 한다. */
    String client;

    static TransactionalMail mail() {
        return new Mailbox();
    }

    static Object invitation() {
        return new Invitations();
    }

    static final class Mailbox implements TransactionalMail {
        private final Map<String, BlockingQueue<Message>> byAddress = new ConcurrentHashMap<>();
        volatile boolean configured = true;

        @Override
        public boolean configured() {
            return configured;
        }

        @Override
        public void send(Message message) {
            of(message.to()).add(message);
        }

        private BlockingQueue<Message> of(String address) {
            return byAddress.computeIfAbsent(address, key -> new LinkedBlockingQueue<>());
        }
    }

    /** 초대 하나를 가입과 같은 트랜잭션에서 한 번만 쓰는 모듈. */
    public static class Invitations {
        private JdbcTemplate jdbc;
        /** 초대를 쓴 다음에 던진다. 되돌아가지 않으면 쓴 표시가 남는다. */
        volatile RuntimeException failure;

        public void claim(String code, String userId) {
            int claimed = jdbc.update(
                "UPDATE synthetic_invitations SET user_id = ? WHERE code = ? AND user_id IS NULL", userId, code);
            if (failure != null) {
                throw failure;
            }
            if (claimed != 1) {
                throw new IllegalArgumentException("refused " + code);
            }
        }
    }

    /** @param token 이 로그인의 액세스 토큰 */
    record Account(String userId, String socialId, String token) {
    }

    record Challenge(String id, String code) {
    }

    record Session(String access, Cookie cookie) {
    }

    record Reply(int status, JsonNode body, MockHttpServletResponse raw) {
        /** "상태" 또는 "상태 오류코드". */
        String outcome() {
            String code = status < 400 ? "" : body.path("code").asText();
            return code.isEmpty() ? "" + status : status + " " + code;
        }

        String text(String field) {
            return body.required(field).asText();
        }
    }

    @BeforeEach
    void prepareDoubles() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS synthetic_invitations"
            + " (code VARCHAR(128) PRIMARY KEY, user_id VARCHAR(36))");
        invitations().jdbc = jdbc;
        invitations().failure = null;
        mailbox().configured = true;
        client = UUID.randomUUID().toString();
    }

    Mailbox mailbox() {
        return (Mailbox) mail;
    }

    Invitations invitations() {
        return (Invitations) invitation;
    }

    // ---------------------------------------------------------------- 메일과 초대

    static String newEmail() {
        return UUID.randomUUID() + "@fitcore.test";
    }

    String newInvitation() {
        String code = "Invite-" + UUID.randomUUID();
        jdbc.update("INSERT INTO synthetic_invitations (code) VALUES (?)", code);
        return code;
    }

    /** 이 초대로 가입한 사용자. 아직 쓰지 않았으면 null */
    String claimedBy(String invitationCode) {
        return jdbc.queryForObject(
            "SELECT user_id FROM synthetic_invitations WHERE code = ?", String.class, invitationCode);
    }

    TransactionalMail.Message nextMail(String email) throws InterruptedException {
        TransactionalMail.Message message = mailbox().of(email).poll(10, TimeUnit.SECONDS);
        assertThat(message).as("mail").isNotNull();
        return message;
    }

    void assertNoMail(String email) throws InterruptedException {
        assertThat(mailbox().of(email).poll(500, TimeUnit.MILLISECONDS)).isNull();
    }

    static String codeIn(TransactionalMail.Message message) {
        Matcher matcher = CODE.matcher(message.text());
        assertThat(matcher.find()).isTrue();
        return matcher.group(1) + matcher.group(2);
    }

    // ---------------------------------------------------------------- 요청

    Reply send(MockHttpServletRequestBuilder request, String token) throws Exception {
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        // 서버는 IP 주소만 받으므로 UUID 의 128비트를 IPv6 주소로 적는다.
        String address = client.replace("-", "").replaceAll("(.{4})(?!$)", "$1:");
        MockHttpServletResponse response =
            mockMvc.perform(request.header("X-Forwarded-For", address)).andReturn().getResponse();
        String body = response.getContentAsString();
        return new Reply(response.getStatus(), json.readTree(body.startsWith("{") ? body : "{}"), response);
    }

    Reply call(String path, Map<String, ?> body, String token) throws Exception {
        return send(post(API + path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), token);
    }

    Reply call(String path, Map<String, ?> body) throws Exception {
        return call(path, body, null);
    }

    Challenge challenge(String startPath, String email, String token) throws Exception {
        Reply started = call(startPath, Map.of("email", email), token);
        assertThat(started.outcome()).isEqualTo("202");
        return new Challenge(started.text("challengeId"), codeIn(nextMail(email)));
    }

    Reply completeSignup(Challenge challenge, String invitationCode) throws Exception {
        return call("/signup/complete", Map.of("challengeId", challenge.id(), "code", challenge.code(),
            "password", PASSWORD, "invitationCode", invitationCode));
    }

    Reply setPassword(String path, Challenge challenge, String password, String token) throws Exception {
        return call(path,
            Map.of("challengeId", challenge.id(), "code", challenge.code(), "password", password), token);
    }

    Reply login(String email, String password) throws Exception {
        return call("/login", Map.of("email", email, "password", password));
    }

    Reply unlink(String token) throws Exception {
        return send(delete(API + "/link"), token);
    }

    Reply exchangeReply(String loginCode) throws Exception {
        return send(post("/api/v1/auth/session/exchange").header("Origin", FRONTEND), loginCode);
    }

    Session exchange(String loginCode) throws Exception {
        Reply reply = exchangeReply(loginCode);
        assertThat(reply.outcome()).isEqualTo("200");
        return new Session(reply.text("accessToken"), reply.raw().getCookie("__Host-fitcore_session"));
    }

    String refresh(Session session) throws Exception {
        return send(post("/api/v1/auth/session/refresh").header("Origin", FRONTEND).cookie(session.cookie()), null)
            .outcome();
    }

    Reply me(String token) throws Exception {
        return send(get("/api/profile/me"), token);
    }

    // ---------------------------------------------------------------- 계정

    /** 실제 API 로 가입하고 교환까지 마친 이메일 계정. */
    Account emailAccount(String email, int ageDays) throws Exception {
        Reply created = completeSignup(challenge(SIGNUP, email, null), newInvitation());
        assertThat(created.outcome()).isEqualTo("201");
        String token = exchange(created.text("loginCode")).access();
        String userId = ownerOf("email", email);
        age(userId, ageDays);
        return new Account(userId, socialId("email", email), token);
    }

    /** 이 기능이 생기기 전에 소셜로 가입한 계정. */
    Account socialAccount(String provider, String subject, String email, int ageDays) {
        String userId = users.saveAndFlush(
            UserProfileEntity.builder().email(email).name("synthetic").build()).getUserId();
        age(userId, ageDays);
        String socialId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            socialId, userId, provider, subject);
        return new Account(userId, socialId, tokenFor(userId, socialId));
    }

    Account socialAccount(String provider, int ageDays) {
        return socialAccount(provider, newSubject(), newEmail(), ageDays);
    }

    static String newSubject() {
        return "S-" + UUID.randomUUID();
    }

    String tokenFor(String userId, String socialId) {
        PrincipalDetails principal = new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), socialId);
        return tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }

    private void age(String userId, int days) {
        jdbc.update("UPDATE user_profiles SET created_at = ? WHERE user_id = ?",
            LocalDateTime.now().minusDays(days), userId);
    }

    /** 이 로그인으로 들어가는 계정. 없으면 null */
    String ownerOf(String provider, String subject) {
        return single("SELECT user_id FROM social_accounts WHERE provider = ? AND provider_id = ?", provider, subject);
    }

    String socialId(String provider, String subject) {
        return single("SELECT id FROM social_accounts WHERE provider = ? AND provider_id = ?", provider, subject);
    }

    int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    int accountsWith(String email) {
        return count("SELECT COUNT(*) FROM user_profiles WHERE email = ?", email);
    }

    private String single(String sql, Object... args) {
        List<String> found = jdbc.queryForList(sql, String.class, args);
        assertThat(found).hasSizeLessThanOrEqualTo(1);
        return found.isEmpty() ? null : found.getFirst();
    }
}
