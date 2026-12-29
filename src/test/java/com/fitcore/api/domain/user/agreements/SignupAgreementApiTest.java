package com.fitcore.api.domain.user.agreements;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 실제 보안 필터 체인, Flyway, H2 로 확인한다. 없어진 데모 로그인의 예전 설정을 남겨 두고 모든 식별자는 합성 값이다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "spring.datasource.url=jdbc:h2:mem:signup-agreement-${random.uuid};DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL;LOCK_TIMEOUT=20000",
    "app.auth.demo-token-enabled=true"
})
class SignupAgreementApiTest {
    private static final String API = "/api/v1/auth/agreements";
    private static final String VERSION = "2026-12-30.1";
    private static final String AGREE = body(VERSION, VERSION, "true");
    private static final String AGREED = AGREE;
    private static final String NOT_AGREED = body(VERSION, VERSION, "false");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private SignupAgreementService service;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private Flyway flyway;

    private record Login(String userId, String socialAccountId, PrincipalDetails principal, String token) {
    }

    // ---------------------------------------------------------------- 명시적 동의

    @Test
    void signingInAndReadingNeverCountAsAcceptance() throws Exception {
        Login login = newLogin();

        for (int i = 0; i < 2; i++) {
            read(login.token()).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json(NOT_AGREED, JsonCompareMode.STRICT));
        }
        assertThat(receipts(login.userId())).isZero();
    }

    @Test
    void explicitAcceptanceIsStoredWithUserVersionsAndUtcTime() throws Exception {
        Login login = newLogin();
        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);

        accept(login.token(), AGREE).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(content().json(AGREED, JsonCompareMode.STRICT));

        read(login.token()).andExpect(status().isOk()).andExpect(content().json(AGREED, JsonCompareMode.STRICT));
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT terms_version, privacy_version FROM signup_agreements WHERE user_id = ?", login.userId());
        assertThat(row).containsEntry("terms_version", VERSION).containsEntry("privacy_version", VERSION);
        assertThat(acceptedAt(login.userId()))
            .isBetween(before, LocalDateTime.now(ZoneOffset.UTC).plusSeconds(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "null",
        "true",
        "[]",
        "{}",
        "{\"termsVersion\":",
        "{\"termsVersion\":\"2026-12-30.1\",\"privacyVersion\":\"2026-12-30.1\"}",
        "{\"termsVersion\":\"2026-12-30.1\",\"privacyVersion\":\"2026-12-30.1\",\"accepted\":false}",
        "{\"termsVersion\":\"2026-12-30.1\",\"privacyVersion\":\"2026-12-30.1\",\"accepted\":null}",
        "{\"termsVersion\":\"2026-12-30.1\",\"privacyVersion\":\"2026-12-30.1\",\"accepted\":\"true\"}",
        "{\"termsVersion\":\"2026-12-30.1\",\"privacyVersion\":\"2026-12-30.1\",\"accepted\":1}",
        "{\"termsVersion\":\"2026-12-30.1\",\"privacyVersion\":\"2026-12-30.1\",\"accepted\":[true]}",
        "{\"termsVersion\":\"2026-12-30.1\",\"accepted\":true}",
        "{\"privacyVersion\":\"2026-12-30.1\",\"accepted\":true}",
        "{\"accepted\":true}"
    })
    void anythingButExplicitTrueWithBothVersionsIsBadRequest(String body) throws Exception {
        Login login = newLogin();

        accept(login.token(), body).andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));

        assertThat(receipts(login.userId())).isZero();
        read(login.token()).andExpect(jsonPath("$.accepted").value(false));
    }

    @ParameterizedTest
    @CsvSource({
        "2026-12-29.1, 2026-12-30.1",
        "2026-12-30.1, 2026-12-29.1",
        "2026-12-30.2, 2026-12-30.2",
        "'', ''",
        "' 2026-12-30.1', 2026-12-30.1"
    })
    void otherVersionsConflict(String terms, String privacy) throws Exception {
        Login login = newLogin();

        accept(login.token(), body(terms, privacy, "true")).andExpect(status().isConflict())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));

        assertThat(receipts(login.userId())).isZero();
    }

    @Test
    void formSubmissionCannotAccept() throws Exception {
        Login login = newLogin();

        mockMvc.perform(bearer(post(API), login.token()).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("termsVersion", VERSION).param("privacyVersion", VERSION).param("accepted", "true"))
            .andExpect(status().isUnsupportedMediaType());

        assertThat(receipts(login.userId())).isZero();
    }

    @Test
    void socialOnlyReceiptRequiresNewAcceptanceAndStaysInHistory() throws Exception {
        Login login = newLogin();
        jdbc.update("INSERT INTO signup_agreements VALUES (?, '2026-12-29.1', '2026-12-29.1', '2026-12-29 01:00:00')",
            login.userId());
        read(login.token()).andExpect(jsonPath("$.accepted").value(false));
        accept(login.token(), body("2026-12-29.1", "2026-12-29.1", "true")).andExpect(status().isConflict());
        assertThat(receipts(login.userId())).isEqualTo(1);
        accept(login.token(), AGREE).andExpect(status().isOk());
        read(login.token()).andExpect(jsonPath("$.accepted").value(true));
        assertThat(receipts(login.userId())).isEqualTo(2);
    }

    @Test
    void receiptForAnOlderVersionDoesNotCoverTheCurrentOne() throws Exception {
        Login login = newLogin();
        jdbc.update("INSERT INTO signup_agreements VALUES (?, ?, '2025-01-01.1', '2025-01-01 00:00:00')",
            login.userId(), VERSION);
        jdbc.update("INSERT INTO signup_agreements VALUES (?, '2025-01-01.1', ?, '2025-01-01 00:00:00')",
            login.userId(), VERSION);

        read(login.token()).andExpect(jsonPath("$.accepted").value(false));
        accept(login.token(), AGREE).andExpect(status().isOk());

        read(login.token()).andExpect(jsonPath("$.accepted").value(true));
        assertThat(receipts(login.userId())).isEqualTo(3);
    }

    // ---------------------------------------------------------------- 반복·동시 요청

    @Test
    void acceptingAgainKeepsTheFirstReceipt() throws Exception {
        Login login = newLogin();
        accept(login.token(), AGREE).andExpect(status().isOk());
        LocalDateTime first = LocalDateTime.of(2026, 12, 29, 1, 2, 3, 456_000);
        jdbc.update("UPDATE signup_agreements SET accepted_at = ? WHERE user_id = ?", first, login.userId());

        accept(login.token(), AGREE).andExpect(status().isOk())
            .andExpect(content().json(AGREED, JsonCompareMode.STRICT));
        accept(login.token(), NOT_AGREED).andExpect(status().isBadRequest());

        assertThat(receipts(login.userId())).isEqualTo(1);
        assertThat(acceptedAt(login.userId())).isEqualTo(first);
    }

    @Test
    void concurrentAcceptancesAllSucceedWithOneReceipt() throws Exception {
        Login login = newLogin();
        int requests = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> pending = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                pending.add(pool.submit(() -> {
                    start.await();
                    return accept(login.token(), AGREE).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> response : pending) {
                assertThat(response.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }
        assertThat(receipts(login.userId())).isEqualTo(1);
    }

    /** 필터를 통과한 요청이 사용자 행을 기다리는 동안 계정 상태가 바뀌면 기록하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
        "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?",
        "DELETE FROM social_accounts WHERE user_id = ?"
    })
    void accountChangeCommittedWhileWaitingWins(String change) throws Exception {
        Login login = newLogin();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> waiting = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE",
                    String.class, login.userId());
                Future<Integer> request = pool.submit(
                    () -> accept(login.token(), AGREE).andReturn().getResponse().getStatus());
                awaitBlockedSession();
                jdbc.update(change, login.userId());
                assertThat(request.isDone()).isFalse();
                return request;
            });
            assertThat(waiting.get(30, TimeUnit.SECONDS)).isEqualTo(401);
        }
        assertThat(receipts(login.userId())).isZero();
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void anonymousAndInvalidTokensAreUnauthorized() throws Exception {
        long before = allReceipts();

        mockMvc.perform(get(API)).andExpect(status().isUnauthorized());
        mockMvc.perform(post(API).contentType(MediaType.APPLICATION_JSON).content(AGREE))
            .andExpect(status().isUnauthorized());
        read("not-a-token").andExpect(status().isUnauthorized());
        accept("not-a-token", AGREE).andExpect(status().isUnauthorized());

        assertThat(allReceipts()).isEqualTo(before);
    }

    @Test
    void demoTokenIsUnauthorizedEvenWithTheOldFlag() throws Exception {
        long before = allReceipts();
        String demo = demoToken();

        read(demo).andExpect(status().isUnauthorized());
        accept(demo, AGREE).andExpect(status().isUnauthorized());

        assertThat(allReceipts()).isEqualTo(before);
    }

    @Test
    void loginWithoutItsCurrentSocialAccountIsUnauthorized() throws Exception {
        Login login = newLogin();
        Login other = newLogin();

        // 소셜 계정을 모르는 토큰, 없는 소셜 계정, 다른 사용자의 소셜 계정
        for (String socialAccountId : Arrays.asList(null, UUID.randomUUID().toString(), other.socialAccountId())) {
            assertDenied(token(login.principal().getUser(), socialAccountId));
        }
        // 다른 사용자에게 옮겨진 소셜 계정
        jdbc.update("UPDATE social_accounts SET user_id = ? WHERE id = ?", other.userId(), login.socialAccountId());
        assertDenied(login.token());

        assertThat(receipts(login.userId())).isZero();
        assertThat(receipts(other.userId())).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"BANNED", "SLEEP"})
    void inactiveUserIsUnauthorized(String accountStatus) throws Exception {
        Login login = newLogin();
        jdbc.update("UPDATE user_profiles SET status = ? WHERE user_id = ?", accountStatus, login.userId());

        assertDenied(login.token());
        // 필터가 먼저 읽은 로그인 정보를 믿지 않는다.
        assertThatThrownBy(() -> service.current(login.principal()))
            .isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.UNAUTHORIZED_ACCESS));
        assertThatThrownBy(() -> service.accept(login.principal(),
            new SignupAgreementRequest(VERSION, VERSION, true))).isInstanceOf(BusinessException.class);

        assertThat(receipts(login.userId())).isZero();
    }

    @ParameterizedTest
    @CsvSource({
        "ROLE_USER, MEMBER", "ROLE_USER, TRAINER", "ROLE_USER, ADMIN", "ROLE_MANAGER, MEMBER", "ROLE_ADMIN, MEMBER"
    })
    void everyApplicationRoleCanReadAndAccept(String role, String accountRole) throws Exception {
        Login login = newLogin();
        jdbc.update("UPDATE user_profiles SET role = ?, account_role = ? WHERE user_id = ?",
            role, accountRole, login.userId());

        read(login.token()).andExpect(status().isOk())
            .andExpect(content().json(NOT_AGREED, JsonCompareMode.STRICT));
        accept(login.token(), AGREE).andExpect(status().isOk())
            .andExpect(content().json(AGREED, JsonCompareMode.STRICT));
    }

    @Test
    void callerSuppliedAccountIdsAreIgnored() throws Exception {
        Login login = newLogin();
        Login other = newLogin();
        String body = "{\"termsVersion\":\"" + VERSION + "\",\"privacyVersion\":\"" + VERSION
            + "\",\"accepted\":true,\"userId\":\"" + other.userId() + "\",\"user_id\":\"" + other.userId()
            + "\",\"socialAccountId\":\"" + other.socialAccountId() + "\"}";

        mockMvc.perform(bearer(post(API), login.token()).param("userId", other.userId())
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andExpect(content().json(AGREED, JsonCompareMode.STRICT));

        assertThat(receipts(login.userId())).isEqualTo(1);
        assertThat(receipts(other.userId())).isZero();
        mockMvc.perform(bearer(get(API), other.token()).param("userId", login.userId()))
            .andExpect(status().isOk()).andExpect(content().json(NOT_AGREED, JsonCompareMode.STRICT));
    }

    // ---------------------------------------------------------------- 재가입

    @Test
    void rejoiningWithTheSameEmailAndSocialIdentityNeedsNewAcceptance() throws Exception {
        String email = UUID.randomUUID() + "@fitcore.test";
        String subject = "synthetic-" + UUID.randomUUID();
        Login original = newLogin(email, subject);
        accept(original.token(), AGREE).andExpect(status().isOk());
        mockMvc.perform(bearer(delete("/api/profile/me"), original.token())).andExpect(status().is2xxSuccessful());

        Login rejoined = newLogin(email, subject);

        assertThat(rejoined.userId()).isNotEqualTo(original.userId());
        assertDenied(original.token());
        read(rejoined.token()).andExpect(status().isOk())
            .andExpect(content().json(NOT_AGREED, JsonCompareMode.STRICT));
        assertThat(receipts(rejoined.userId())).isZero();
        assertThat(receipts(original.userId())).isEqualTo(1);

        accept(rejoined.token(), AGREE).andExpect(status().isOk());
        assertThat(receipts(rejoined.userId())).isEqualTo(1);

        // 보관 기간이 지나 예전 계정을 지우면 그 기록만 함께 사라진다.
        assertThat(purger.purgeUser(original.userId(), LocalDateTime.of(2100, 1, 1, 0, 0))).isNotEmpty();
        assertThat(receipts(original.userId())).isZero();
        read(rejoined.token()).andExpect(jsonPath("$.accepted").value(true));
    }

    // ---------------------------------------------------------------- 저장 구조와 다른 동의

    @Test
    void flywayCreatesATableWithoutTrackingColumns() {
        assertThat(flyway.info().applied())
            .anyMatch(migration -> migration.getVersion() != null && "27".equals(migration.getVersion().getVersion()));
        assertThat(jdbc.queryForList("SELECT LOWER(column_name) FROM information_schema.columns"
            + " WHERE LOWER(table_name) = 'signup_agreements'", String.class))
            .containsExactlyInAnyOrder("user_id", "terms_version", "privacy_version", "accepted_at");
    }

    @Test
    void otherConsentsAndSignupAgreementsNeverStandInForEachOther() throws Exception {
        Login agreed = newLogin();
        accept(agreed.token(), AGREE).andExpect(status().isOk());
        for (String table : List.of("trainer_privacy_consents", "trainer_privacy_consent_audit")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE user_id = ?",
                Integer.class, agreed.userId())).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_share_consents WHERE member_id = ?",
            Integer.class, agreed.userId())).isZero();

        Login consented = newLogin();
        for (String purpose : List.of("SERVICE", "SENSITIVE", "QUALITY")) {
            jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version)"
                + " VALUES (?, ?, 1, ?)", consented.userId(), purpose, VERSION);
        }
        read(consented.token()).andExpect(jsonPath("$.accepted").value(false));
    }

    // ---------------------------------------------------------------- helpers

    private static String body(String terms, String privacy, String accepted) {
        return "{\"termsVersion\":\"" + terms + "\",\"privacyVersion\":\"" + privacy + "\",\"accepted\":" + accepted + "}";
    }

    private Login newLogin() {
        return newLogin(UUID.randomUUID() + "@fitcore.test", "synthetic-" + UUID.randomUUID());
    }

    private Login newLogin(String email, String subject) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(email).status(UserStatus.ACTIVE).build());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), subject);
        return new Login(user.getUserId(), socialAccountId, new PrincipalDetails(user, Map.of(), socialAccountId),
            token(user, socialAccountId));
    }

    private String token(UserProfileEntity user, String socialAccountId) {
        PrincipalDetails principal = new PrincipalDetails(user, Map.of(), socialAccountId);
        return tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }

    private static String demoToken() {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString("{\"sub\":\"interviewer.demo@fit-core.local\",\"demo\":true}"
                .getBytes(StandardCharsets.UTF_8)) + ".demo";
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder bearer(
        org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, String token) {
        return request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
    }

    private ResultActions read(String token) throws Exception {
        return mockMvc.perform(bearer(get(API), token));
    }

    private ResultActions accept(String token, String body) throws Exception {
        return mockMvc.perform(bearer(post(API), token).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 거부 이유를 구분할 수 없는 같은 응답이어야 한다. */
    private void assertDenied(String token) throws Exception {
        for (ResultActions response : List.of(read(token), accept(token, AGREE))) {
            response.andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.code").value("U003"))
                .andExpect(jsonPath("$.accepted").doesNotExist());
        }
    }

    private int receipts(String userId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM signup_agreements WHERE user_id = ?", Integer.class, userId);
        return count == null ? 0 : count;
    }

    private long allReceipts() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM signup_agreements", Long.class);
        return count == null ? 0 : count;
    }

    private LocalDateTime acceptedAt(String userId) {
        return jdbc.queryForObject("SELECT accepted_at FROM signup_agreements WHERE user_id = ?",
            LocalDateTime.class, userId);
    }

    private void awaitBlockedSession() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (Integer.valueOf(0).equals(jdbc.queryForObject(
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL", Integer.class))) {
            assertThat(System.nanoTime()).as("요청이 사용자 행을 기다리지 않았다").isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
        }
    }
}
