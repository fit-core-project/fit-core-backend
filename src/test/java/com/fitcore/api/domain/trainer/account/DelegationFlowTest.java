package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.fitcore.api.domain.trainer.invitation.InvitationException;
import com.fitcore.api.domain.trainer.invitation.SignupInvitation;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxService;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.auth.session.LoginSessionService;

/**
 * 초대, MFA, 개별 권한, 화면 모드(CONTRACT29.md). 실제 보안 필터 체인, 서명된 JWT, H2 로 확인한다. 모든 식별자는 합성 값이다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + DelegationFlowTest.OWNER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DelegationFlowTest {
    static final String OWNER_SUBJECT = "synthetic-owner-delegation-grants";
    private static final String ADMIN = "/api/v1/admin/delegation";
    private static final String AUTH = "/api/v1/auth/delegation/";
    private static final String PREVIEW = "/auth/delegation/preview";
    private static final String MODE = "/api/v1/auth/mode";
    private static final String REASON = "{\"reasonCode\":\"OTHER\",\"restoreTrainer\":true}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private LoginSessionService sessions;
    @Autowired
    private UserRepository users;
    @Autowired
    private SocialAccountRepository socials;
    @Autowired
    private MasterBootstrapService master;
    @Autowired
    private OwnerSandboxService sandbox;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private ResearchGuard researchGuard;
    @Autowired
    private OperatorGuard operatorGuard;
    @Autowired
    private SignupInvitation signupInvitation;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping routes;

    private Person owner;
    private String ownerToken;

    private record Person(String userId, String socialId, String email) {
    }

    /** 인증 앱. 이미 쓴 단계는 서버가 거절하므로 다음 단계의 코드를 낸다. */
    private static final class Authenticator {
        private final byte[] secret;
        private long lastStep;

        private Authenticator(String base32) {
            secret = decode(base32);
        }

        String next() {
            long current = Instant.now().getEpochSecond() / DelegationTotp.STEP_SECONDS;
            lastStep = Math.max(current, lastStep + 1);
            return DelegationTotp.code(secret, lastStep);
        }

        String wrong() {
            long current = Instant.now().getEpochSecond() / DelegationTotp.STEP_SECONDS;
            List<String> valid = new ArrayList<>();
            for (long step = current - 2; step <= current + 3; step++) {
                valid.add(DelegationTotp.code(secret, step));
            }
            int guess = 0;
            while (valid.contains("%06d".formatted(guess))) {
                guess++;
            }
            return "%06d".formatted(guess);
        }

        private static byte[] decode(String base32) {
            var bits = new StringBuilder();
            for (char letter : base32.toCharArray()) {
                String five = Integer.toBinaryString("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(letter));
                bits.append("0".repeat(5 - five.length())).append(five);
            }
            byte[] bytes = new byte[bits.length() / 8];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);
            }
            return bytes;
        }
    }

    @BeforeEach
    void signInOwner() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", OWNER_SUBJECT);
        owner = person(OWNER_SUBJECT);
        master.onVerifiedLogin(socials.findById(owner.socialId()).orElseThrow());
        ownerToken = login(owner);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    // ---------------------------------------------------------------- 초대에서 권한까지

    @Test
    void anInviteBecomesAGrantOnlyAfterTheInvitedLoginAndACode() throws Exception {
        String email = "Invited." + UUID.randomUUID() + "@FitCore.test";
        String created = call("POST", ADMIN + "/invites", ownerToken,
            "{\"email\":\" " + email.toUpperCase() + "\",\"grantType\":\"RESEARCHER\"}")
            .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(); // 공백이 든 이메일
        assertThat(created).contains("C001");
        String invite = invite(email, "RESEARCHER");

        // 로그인하지 않아도 어느 이메일로 들어와야 하는지는 알 수 있다.
        call("POST", PREVIEW, null, tokenBody(invite)).andExpect(status().isOk())
            .andExpect(jsonPath("$.grantType").value("RESEARCHER"))
            .andExpect(jsonPath("$.maskedEmail").value(Matchers.startsWith("In***@")))
            .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));

        // 초대받은 이메일로 가입해도 아무 권한이 없다.
        Person invited = person("k-" + UUID.randomUUID(), email.toLowerCase());
        String token = login(invited);
        Map<String, Object> account = account(invited);
        assertNothing(invited, token);

        Authenticator app = enroll(token, invite);
        assertNothing(invited, token);
        call("POST", AUTH + "activate", token, activateBody(invite, app.wrong())).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("MFA_CODE_INVALID"));
        assertNothing(invited, token);

        call("POST", AUTH + "activate", token, activateBody(invite, app.next())).andExpect(status().isOk())
            .andExpect(jsonPath("$.grantType").value("RESEARCHER"))
            .andExpect(jsonPath("$.mfaVerifiedUntil").exists());

        assertThat(allowed("researchGuard", token, invited.userId())).isTrue();
        assertThat(allowed("operatorGuard", token, invited.userId())).isFalse();
        call("GET", MODE, token, null).andExpect(jsonPath("$.grants").value(Matchers.contains("RESEARCHER")))
            .andExpect(jsonPath("$.access.research").value(true))
            .andExpect(jsonPath("$.access.operator").value(false))
            // 연구자는 화면 단계를 올리지 않는다.
            .andExpect(jsonPath("$.availableModes").value(Matchers.contains("MEMBER")));
        // 역할, 상태, 세대, 토큰은 그대로다.
        assertThat(account(invited)).isEqualTo(account);

        call("GET", ADMIN, ownerToken, null).andExpect(status().isOk())
            .andExpect(jsonPath("$.invites[?(@.maskedEmail =~ /In.*/)]").isEmpty())
            .andExpect(jsonPath("$.grants[?(@.accountId == '" + invited.userId() + "')].active").value(true));
        assertThat(actions(invited)).containsExactly("GRANT_ACTIVATED");
    }

    @Test
    void anInviteWorksOnceForItsEmailWithin24Hours() throws Exception {
        Person invited = person();
        Person other = person();
        String token = login(invited);
        String invite = invite(invited.email(), "OPERATOR");

        for (String step : List.of("enroll", "activate")) {
            call("POST", AUTH + step, login(other), activateBody(invite, "000000")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVITE_EMAIL_MISMATCH"));
            call("POST", AUTH + step, null, activateBody(invite, "000000")).andExpect(status().isUnauthorized());
        }
        call("POST", AUTH + "activate", token, activateBody(invite, "000000")).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("MFA_NOT_ENROLLED"));

        Authenticator app = enroll(token, invite);
        call("POST", AUTH + "activate", token, activateBody(invite, app.next())).andExpect(status().isOk());
        assertInvalid(invite, token, 404, "INVITE_INVALID");

        // 같은 이메일과 권한으로 다시 초대하면 예전 초대는 끝난다. 다른 권한의 초대는 그대로다.
        String first = invite(other.email(), "OPERATOR");
        String research = invite(other.email(), "RESEARCHER");
        String second = invite(other.email().toUpperCase(), "OPERATOR");
        String otherToken = login(other);
        assertInvalid(first, otherToken, 404, "INVITE_INVALID");
        call("POST", PREVIEW, null, tokenBody(research)).andExpect(status().isOk());

        String inviteId = inviteId(second);
        call("DELETE", ADMIN + "/invites/" + inviteId, ownerToken, null).andExpect(status().isNoContent());
        assertInvalid(second, otherToken, 404, "INVITE_INVALID");
        call("DELETE", ADMIN + "/invites/" + inviteId, ownerToken, null).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("INVITE_NOT_FOUND"));

        Map<String, Object> times = jdbc.queryForMap(
            "SELECT created_at, expires_at FROM delegation_invites WHERE invite_id = ?", inviteId(research));
        assertThat(Duration.between(time(times, "CREATED_AT"), time(times, "EXPIRES_AT"))).isEqualTo(Duration.ofHours(24));
        jdbc.update("UPDATE delegation_invites SET expires_at = ? WHERE invite_id = ?", ago(Duration.ZERO), inviteId(research));
        assertInvalid(research, otherToken, 410, "INVITE_EXPIRED");
        assertNothing(other, otherToken);
    }

    /** 프로필의 이메일은 제공자가 알려 준 값이라 남의 주소일 수 있다. 지금 연결된 이메일 로그인만 초대와 비교한다. */
    @Test
    void onlyTheVerifiedEmailLoginOfTheAccountMatchesAnInvite() throws Exception {
        String address = UUID.randomUUID() + "@fitcore.test";
        Person borrowed = unverified("k-" + UUID.randomUUID(), address);
        Person verified = person("k-" + UUID.randomUUID(), UUID.randomUUID() + "@fitcore.test");
        String invite = invite(address, "OPERATOR");
        assertMismatch(invite, login(borrowed));
        assertMismatch(invite, login(verified));

        // 주소가 같은 프로필이 따로 있어도 메일함을 확인한 계정이 받는다.
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ? AND provider = 'email'",
            address, verified.userId());
        assertMismatch(invite, login(borrowed));
        String token = login(verified);
        Authenticator app = enroll(token, invite);

        // 등록한 뒤에 이메일 로그인을 해제했으면 활성화할 수 없다.
        jdbc.update("DELETE FROM social_accounts WHERE user_id = ? AND provider = 'email'", verified.userId());
        call("POST", AUTH + "activate", token, activateBody(invite, app.next())).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("INVITE_EMAIL_MISMATCH"));
        assertNothing(verified, token);
        verifyEmail(verified, address);
        call("POST", AUTH + "activate", token, activateBody(invite, app.next())).andExpect(status().isOk());
        assertNothing(borrowed, login(borrowed));
    }

    /** 소셜 가입과 일반 초대가 쓰는 초대 모듈은 이 토큰을 모른다. */
    @Test
    void theOrdinaryInvitationModuleRefusesTheToken() throws Exception {
        Person invited = person();
        String invite = invite(invited.email(), "OPERATOR");
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
            .executeWithoutResult(status -> signupInvitation.claim(invite, invited.userId())))
            .isInstanceOf(InvitationException.class);
        call("POST", PREVIEW, null, tokenBody(invite)).andExpect(status().isOk());
    }

    @Test
    void requestsAcceptOnlyTheExactForms() throws Exception {
        for (String body : List.of("{}", "{\"email\":\"a@b.test\"}", "{\"email\":\"a@b.test\",\"grantType\":0}",
            "{\"email\":\"a@b.test\",\"grantType\":\"OWNER\"}", "{\"email\":\"a@b.test\",\"grantType\":\"operator\"}",
            "{\"email\":\"not-an-email\",\"grantType\":\"OPERATOR\"}", "{\"email\":null,\"grantType\":\"OPERATOR\"}",
            // 소문자로 바꾸면 kim@b.test 가 되는 켈빈 기호
            "{\"email\":\"\\u212Aim@b.test\",\"grantType\":\"OPERATOR\"}")) {
            call("POST", ADMIN + "/invites", ownerToken, body).andExpect(status().isBadRequest());
        }
        String token = login(person());
        for (String body : List.of("{}", "{\"inviteToken\":\"short\"}", tokenBody("G".repeat(64)))) {
            call("POST", PREVIEW, null, body).andExpect(status().isBadRequest());
            call("POST", AUTH + "enroll", token, body).andExpect(status().isBadRequest());
        }
        for (String body : List.of("{}", "{\"code\":\"12345\"}", "{\"code\":\"1234567\"}", "{\"code\":\"12345a\"}")) {
            call("POST", AUTH + "challenge", token, body).andExpect(status().isBadRequest());
        }
        for (String body : List.of("{}", "{\"mode\":\"OWNER\"}", "{\"mode\":2}", "{\"mode\":\"member\"}")) {
            call("PUT", MODE, token, body).andExpect(status().isBadRequest());
        }
        call("POST", PREVIEW, null, tokenBody("0".repeat(64))).andExpect(status().isNotFound());
    }

    @Test
    void simultaneousActivationsUseTheInviteOnce() throws Exception {
        Person invited = person();
        String invite = invite(invited.email(), "OPERATOR");
        List<String> logins = List.of(login(invited), login(invited));
        Authenticator app = enroll(logins.get(0), invite);
        List<String> codes = List.of(app.next(), app.next()); // 둘 다 맞는 코드라 초대만이 하나를 막는다.

        List<Callable<Integer>> attempts = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            String token = logins.get(i);
            String body = activateBody(invite, codes.get(i));
            attempts.add(() -> call("POST", AUTH + "activate", token, body).andReturn().getResponse().getStatus());
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Integer> results = new ArrayList<>();
            for (Future<Integer> result : pool.invokeAll(attempts)) {
                results.add(result.get());
            }
            assertThat(results).containsOnlyOnce(200);
            assertThat(results).filteredOn(result -> result != 200).allMatch(List.of(404, 503)::contains);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("delegation_grants", "user_id", invited.userId())).isEqualTo(1);
        assertThat(actions(invited)).containsOnlyOnce("GRANT_ACTIVATED");
    }

    @Test
    void theDatabaseHoldsNoUsableTokenEmailOrSecret() throws Exception {
        Person invited = person();
        String invite = invite(invited.email(), "RESEARCHER");
        String response = call("POST", AUTH + "enroll", login(invited), tokenBody(invite)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enrolled").value(false)).andExpect(jsonPath("$.issuer").value("FitCore"))
            .andReturn().getResponse().getContentAsString();
        String secret = JsonPath.read(response, "$.secret");
        assertThat(secret).matches("[A-Z2-7]{32}");
        assertThat((String) JsonPath.read(response, "$.otpauthUri"))
            .startsWith("otpauth://totp/FitCore%3A").contains("secret=" + secret, "issuer=FitCore")
            .doesNotContain(invited.email());

        String stored = List.of("delegation_invites", "delegation_grants", "delegation_mfa", "delegation_audit",
            "auth_login_states").stream().map(table -> jdbc.queryForList("SELECT * FROM " + table).toString())
            .reduce("", String::concat);
        assertThat(stored).isNotBlank().doesNotContain(invite, secret, invited.email());
    }

    // ---------------------------------------------------------------- MFA

    @Test
    void mfaBelongsToOneLoginAndSurvivesOnlyItsOwnRefresh() throws Exception {
        Person researcher = person();
        String first = login(researcher);
        Authenticator app = grant(researcher, first, "RESEARCHER");
        assertThat(allowed("researchGuard", first, researcher.userId())).isTrue();

        // 같은 사람의 다른 로그인은 따로 확인해야 한다.
        String second = login(researcher);
        assertThat(allowed("researchGuard", second, researcher.userId())).isFalse();
        call("GET", MODE, second, null).andExpect(jsonPath("$.mfa.required").value(true))
            .andExpect(jsonPath("$.mfa.verified").value(false)).andExpect(jsonPath("$.access.research").value(false));

        // 로그인 세션으로 바꾼 토큰은 같은 로그인이다.
        String refreshed = sessions.exchange(tokens.getAuthentication(first), null).access().value();
        assertThat(refreshed).isNotEqualTo(first);
        assertThat(allowed("researchGuard", refreshed, researcher.userId())).isTrue();

        String code = app.next();
        call("POST", AUTH + "challenge", second, codeBody(code)).andExpect(status().isOk())
            .andExpect(jsonPath("$.mfaVerifiedUntil").exists());
        assertThat(allowed("researchGuard", second, researcher.userId())).isTrue();
        // 한 번 쓴 코드는 다른 로그인에서도 다시 쓸 수 없다.
        call("POST", AUTH + "challenge", login(researcher), codeBody(code)).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("MFA_CODE_INVALID"));

        jdbc.update("UPDATE auth_login_states SET mfa_verified_at = ? WHERE user_id = ?",
            ago(Duration.ofHours(8).minusMinutes(1)), researcher.userId());
        assertThat(allowed("researchGuard", second, researcher.userId())).isTrue();
        jdbc.update("UPDATE auth_login_states SET mfa_verified_at = ? WHERE user_id = ?",
            ago(Duration.ofHours(8)), researcher.userId());
        assertThat(allowed("researchGuard", second, researcher.userId())).isFalse();
        assertThat(allowed("researchGuard", refreshed, researcher.userId())).isFalse();
    }

    @Test
    void fiveWrongCodesLockOnlyThatAccountsMfa() throws Exception {
        Person researcher = person();
        String token = login(researcher);
        Authenticator app = grant(researcher, token, "RESEARCHER");
        String another = login(researcher);

        for (int attempt = 1; attempt < 5; attempt++) {
            call("POST", AUTH + "challenge", another, codeBody(app.wrong())).andExpect(status().isBadRequest());
        }
        call("POST", AUTH + "challenge", another, codeBody(app.wrong())).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("MFA_LOCKED")).andExpect(header().string("Retry-After", "900"));
        // 맞는 코드도, 다른 로그인도 기다려야 한다.
        String valid = app.next();
        for (String login : List.of(another, login(researcher))) {
            call("POST", AUTH + "challenge", login, codeBody(valid)).andExpect(status().isTooManyRequests());
        }
        assertThat(actions(researcher)).contains("MFA_LOCKED");
        // 이미 확인한 로그인과 일반 기능, 소유자는 그대로다.
        assertThat(allowed("researchGuard", token, researcher.userId())).isTrue();
        call("GET", "/api/trainer/me", another, null).andExpect(status().isOk());
        call("GET", "/api/admin/audit-logs", ownerToken, null).andExpect(status().isOk());

        jdbc.update("UPDATE delegation_mfa SET locked_until = ? WHERE user_id = ?", ago(Duration.ZERO), researcher.userId());
        call("POST", AUTH + "challenge", another, codeBody(valid)).andExpect(status().isOk());
    }

    @Test
    void aStolenLoginWithAnotherInviteCannotReplaceAWorkingAuthenticator() throws Exception {
        Person researcher = person();
        String token = login(researcher);
        Authenticator app = grant(researcher, token, "RESEARCHER");

        String invite = invite(researcher.email(), "OPERATOR");
        String another = login(researcher);
        call("POST", AUTH + "enroll", another, tokenBody(invite)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enrolled").value(true)).andExpect(jsonPath("$.secret").doesNotExist())
            .andExpect(jsonPath("$.otpauthUri").doesNotExist());
        call("POST", AUTH + "activate", another, activateBody(invite, app.wrong())).andExpect(status().isBadRequest());
        call("POST", AUTH + "activate", another, activateBody(invite, app.next())).andExpect(status().isOk());
        assertThat(allowed("operatorGuard", another, researcher.userId())).isTrue();
        assertThat(allowed("researchGuard", another, researcher.userId())).isTrue();
    }

    @Test
    void aTokenThatDoesNotNameItsLoginCannotHoldMfaOrAMode() throws Exception {
        Person invited = person();
        String invite = invite(invited.email(), "RESEARCHER");
        String unknown = login(new Person(invited.userId(), null, invited.email()));
        for (String step : List.of("enroll", "activate", "challenge")) {
            call("POST", AUTH + step, unknown, activateBody(invite, "000000")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REAUTH_REQUIRED"));
        }
        call("PUT", MODE, unknown, "{\"mode\":\"MEMBER\"}").andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("REAUTH_REQUIRED"));
        call("GET", MODE, unknown, null).andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("MEMBER"));
    }

    // ---------------------------------------------------------------- 경계

    /** 앞으로 생기는 관리자 경로도 자동으로 포함된다. */
    @Test
    void aVerifiedDelegateOpensNoExistingAdminOrOwnerRoute() throws Exception {
        Person delegate = person();
        String token = login(delegate);
        Authenticator app = grant(delegate, token, "OPERATOR");
        grantAgain(delegate, token, app, "RESEARCHER");
        assertThat(allowed("operatorGuard", token, delegate.userId())).isTrue();
        call("PUT", MODE, token, "{\"mode\":\"ADMIN\"}").andExpect(status().isOk());
        Map<String, Object> ownerBefore = account(owner);

        List<String> checked = new ArrayList<>();
        for (var info : routes.getHandlerMethods().keySet()) {
            for (String pattern : info.getPatternValues()) {
                if (!pattern.matches("/api/(v1/)?admin/.*|/api/dev/.*")) {
                    continue;
                }
                for (RequestMethod method : info.getMethodsCondition().getMethods()) {
                    String path = pattern.replaceAll("\\{[^/]+}", owner.userId());
                    int status = call(method.name(), path, token, "{}").andReturn().getResponse().getStatus();
                    assertThat(status).as(method + " " + path).isEqualTo(403);
                    checked.add(method + " " + pattern);
                }
            }
        }
        assertThat(checked).contains("POST /api/admin/accounts/{accountId}/role", "GET /api/admin/ai-budget",
            "POST /api/v1/admin/sandbox", "POST /api/v1/admin/sandbox/enter", "GET /api/v1/admin/delegation",
            "POST /api/v1/admin/delegation/invites", "DELETE /api/v1/admin/delegation/grants/{grantId}");
        assertThat(account(owner)).isEqualTo(ownerBefore);
        call("GET", "/api/trainer/me", token, null).andExpect(jsonPath("$.role").value("MEMBER"))
            .andExpect(jsonPath("$.owner").value(false));
    }

    /** 기존 ADMIN 위임은 account_audit_logs 의 마지막 행이 근거라서, 개별 권한의 이력이 그 표에 섞이면 끝나 버린다. */
    @Test
    void anExistingDelegatedAdminKeepsWorkingButCannotManageGrants() throws Exception {
        Person admin = person();
        call("POST", "/api/admin/accounts/" + admin.userId() + "/role", ownerToken, "{\"role\":\"ADMIN\"}")
            .andExpect(status().isNoContent());
        String token = login(admin);
        for (String path : List.of(ADMIN, ADMIN + "/audit")) {
            call("GET", path, token, null).andExpect(status().isForbidden());
        }
        call("POST", ADMIN + "/invites", token, "{\"email\":\"a@b.test\",\"grantType\":\"OPERATOR\"}")
            .andExpect(status().isForbidden());

        grant(admin, token, "RESEARCHER");
        call("GET", "/api/admin/audit-logs", token, null).andExpect(status().isOk());
        call("DELETE", ADMIN + "/grants/" + grantId(admin, "RESEARCHER"), token, null).andExpect(status().isForbidden());
        call("DELETE", ADMIN + "/grants/" + grantId(admin, "RESEARCHER"), ownerToken, null)
            .andExpect(status().isNoContent());
        call("GET", "/api/admin/audit-logs", token, null).andExpect(status().isOk());
    }

    @Test
    void revocationAppliesToTheNextRequestAndRemovesTheUnusedAuthenticator() throws Exception {
        Person delegate = person();
        String token = login(delegate);
        Authenticator app = grant(delegate, token, "OPERATOR");
        grantAgain(delegate, token, app, "RESEARCHER");
        Map<String, Object> account = account(delegate);
        call("PUT", MODE, token, "{\"mode\":\"ADMIN\"}").andExpect(jsonPath("$.mode").value("ADMIN"));

        String operator = grantId(delegate, "OPERATOR");
        call("DELETE", ADMIN + "/grants/" + operator, ownerToken, null).andExpect(status().isNoContent());
        assertThat(allowed("operatorGuard", token, delegate.userId())).isFalse();
        assertThat(allowed("researchGuard", token, delegate.userId())).isTrue();
        call("GET", MODE, token, null).andExpect(jsonPath("$.mode").value("MEMBER"))
            .andExpect(jsonPath("$.availableModes").value(Matchers.contains("MEMBER")));
        call("DELETE", ADMIN + "/grants/" + operator, ownerToken, null).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("GRANT_NOT_FOUND"));

        call("DELETE", ADMIN + "/grants/" + grantId(delegate, "RESEARCHER"), ownerToken, null)
            .andExpect(status().isNoContent());
        assertNothing(delegate, token);
        assertThat(count("delegation_mfa", "user_id", delegate.userId())).isZero();
        call("POST", AUTH + "challenge", token, codeBody(app.next())).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("DELEGATION_REQUIRED"));
        // 로그인과 계정은 그대로다.
        assertThat(account(delegate)).isEqualTo(account);

        // 다시 초대받으면 새 인증 앱을 등록한다. 잃어버린 앱을 되찾는 방법이기도 하다.
        grant(delegate, token, "OPERATOR");
        assertThat(allowed("operatorGuard", token, delegate.userId())).isTrue();

        assertThat(actions(delegate)).containsExactly("GRANT_ACTIVATED", "GRANT_REVOKED", "GRANT_REVOKED",
            "GRANT_ACTIVATED", "GRANT_ACTIVATED");
        call("GET", ADMIN + "/audit?size=2", ownerToken, null).andExpect(status().isOk())
            .andExpect(jsonPath("$.content.length()").value(2))
            .andExpect(jsonPath("$.content[0].action").value("GRANT_ACTIVATED"))
            .andExpect(jsonPath("$.content[0].targetId").value(delegate.userId()))
            .andExpect(jsonPath("$.content[0].inviteId").exists())
            .andExpect(jsonPath("$.totalElements").value(count("delegation_audit")));
        String revoked = call("GET", ADMIN + "/audit?size=50", ownerToken, null)
            .andReturn().getResponse().getContentAsString();
        assertThat((List<String>) JsonPath.read(revoked, "$.content[?(@.action == 'GRANT_REVOKED' && @.targetId == '"
            + delegate.userId() + "')].actorId")).containsOnly(owner.userId()).hasSize(2);
    }

    @Test
    void aGrantEndsWithSuspensionRoleChangeOrItsOwnerAndNeverComesBack() throws Exception {
        Person suspended = person();
        grant(suspended, login(suspended), "RESEARCHER");
        for (String action : List.of("suspend", "restore")) {
            call("POST", "/api/admin/accounts/" + suspended.userId() + "/" + action, ownerToken, REASON)
                .andExpect(status().isOk());
        }
        assertNothing(suspended, login(suspended));

        Person promoted = person();
        grant(promoted, login(promoted), "RESEARCHER");
        for (String role : List.of("TRAINER", "MEMBER")) {
            call("POST", "/api/admin/accounts/" + promoted.userId() + "/role", ownerToken, "{\"role\":\"" + role + "\"}")
                .andExpect(status().isNoContent());
            assertNothing(promoted, login(promoted));
        }
        call("GET", ADMIN, ownerToken, null)
            .andExpect(jsonPath("$.grants[?(@.accountId == '" + promoted.userId() + "')].active").value(false));

        Person delegate = person();
        String token = login(delegate);
        grant(delegate, token, "RESEARCHER");
        String pending = invite(delegate.email(), "OPERATOR");
        // 소유자를 확인할 수 없는 동안에는 멈추고, 확인되면 이어진다.
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", owner.userId());
        assertThat(allowed("researchGuard", token, delegate.userId())).isFalse();
        call("POST", PREVIEW, null, tokenBody(pending)).andExpect(status().isNotFound());
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", owner.userId());
        assertThat(allowed("researchGuard", token, delegate.userId())).isTrue();

        signInOwner(); // 같은 카카오 식별자가 다른 계정에 연결된 새 소유자는 예전 소유자의 권한과 초대를 잇지 않는다.
        assertNothing(delegate, token);
        assertInvalid(pending, token, 404, "INVITE_INVALID");
    }

    @Test
    void guardsTrustOnlyTheLoginOfThisRequest() throws Exception {
        Person researcher = person();
        String token = login(researcher);
        grant(researcher, token, "RESEARCHER");
        assertThat(context.getBean("researchGuard")).isSameAs(researchGuard);

        SecurityContextHolder.clearContext();
        assertThat(researchGuard.allowed(researcher.userId())).isFalse();
        for (String other : new String[] {null, "", owner.userId(), researcher.userId().toUpperCase()}) {
            assertThat(allowed("researchGuard", token, other)).isFalse();
        }
        assertThat(allowed("researchGuard", ownerToken, researcher.userId())).isFalse();
        // 소유자도 권한을 받기 전에는 아니다. 자기 이메일을 초대해 받을 수 있고 소유자 권한은 그대로다.
        assertThat(allowed("researchGuard", ownerToken, owner.userId())).isFalse();
        Map<String, Object> before = account(owner);
        grant(owner, ownerToken, "RESEARCHER");
        assertThat(allowed("researchGuard", ownerToken, owner.userId())).isTrue();
        assertThat(account(owner)).isEqualTo(before);
        // MFA 를 확인하지 않은 소유자의 다른 로그인도 소유자 기능은 모두 쓴다.
        call("GET", ADMIN, login(owner), null).andExpect(status().isOk());
    }

    @Test
    void theSandboxStaysSeparate() throws Exception {
        sandbox.create(tokens.getAuthentication(ownerToken));
        assertThat(SandboxPersona.values()).hasSize(11);
        grant(owner, ownerToken, "RESEARCHER");
        int states = count("auth_login_states");

        for (List<String> route : List.of(List.of("GET", MODE), List.of("PUT", MODE), List.of("POST", PREVIEW),
            List.of("POST", AUTH + "enroll"), List.of("POST", AUTH + "activate"), List.of("POST", AUTH + "challenge"))) {
            mockMvc.perform(build(route.get(0), route.get(1), ownerToken, "{\"mode\":\"ADMIN\"}")
                    .header(SandboxFilter.HEADER, "TRAINER"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
        }
        // 합성 계정으로 처리하는 요청에서는 소유자의 연구자 권한도 쓰지 못한다.
        var persona = sandbox.principal(owner.userId(), SandboxPersona.TRAINER);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(persona, null, persona.getAuthorities()));
        assertThat(researchGuard.allowed(owner.userId())).isFalse();
        assertThat(researchGuard.allowed(persona.getUser().getUserId())).isFalse();
        assertThat(count("auth_login_states")).isEqualTo(states);
        assertThat(count("user_profiles", "sandbox_owner_id", owner.userId())).isEqualTo(11);
    }

    // ---------------------------------------------------------------- 화면 모드

    @Test
    void modesGoUpToTheHighestScreenAndNeverChangeTheAccount() throws Exception {
        Person member = person();
        Person trainer = person();
        call("POST", "/api/admin/accounts/" + trainer.userId() + "/role", ownerToken, "{\"role\":\"TRAINER\"}")
            .andExpect(status().isNoContent());

        assertModes(member, login(member), "MEMBER", List.of("MEMBER"), false);
        assertModes(trainer, login(trainer), "TRAINER", List.of("MEMBER", "TRAINER"), true);
        // 소유자는 ADMIN 인 채로 트레이너로도 일한다. 소유자가 위임한 관리자는 그렇지 않다.
        assertModes(owner, ownerToken, "ADMIN", List.of("MEMBER", "TRAINER", "ADMIN"), true);
        Person delegate = person();
        call("POST", "/api/admin/accounts/" + delegate.userId() + "/role", ownerToken, "{\"role\":\"ADMIN\"}")
            .andExpect(status().isNoContent());
        assertModes(delegate, login(delegate), "ADMIN", List.of("MEMBER", "TRAINER", "ADMIN"), false);

        // 근거 없는 ADMIN 값은 회원이다.
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", member.userId());
        assertModes(member, login(member), "MEMBER", List.of("MEMBER"), false);
        call("GET", MODE, null, null).andExpect(status().isUnauthorized());
    }

    @Test
    void choosingALowerScreenDoesNotLockTheOwnerOutAndLastsForThatLoginOnly() throws Exception {
        String another = login(owner);
        call("PUT", MODE, ownerToken, "{\"mode\":\"MEMBER\"}").andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value("MEMBER")).andExpect(jsonPath("$.owner").value(true))
            .andExpect(jsonPath("$.access.admin").value(true))
            .andExpect(jsonPath("$.availableModes").value(Matchers.contains("MEMBER", "TRAINER", "ADMIN")));
        call("GET", ADMIN, ownerToken, null).andExpect(status().isOk());
        call("GET", MODE, another, null).andExpect(jsonPath("$.mode").value("ADMIN"));

        String refreshed = sessions.exchange(tokens.getAuthentication(ownerToken), null).access().value();
        call("GET", MODE, refreshed, null).andExpect(jsonPath("$.mode").value("MEMBER"));
        call("PUT", MODE, refreshed, "{\"mode\":\"ADMIN\"}").andExpect(jsonPath("$.mode").value("ADMIN"));
    }

    @Test
    void anOperatorReachesTheAdminScreenOnlyWithMfaAndByChoice() throws Exception {
        Person operator = person();
        String token = login(operator);
        Authenticator app = grant(operator, token, "OPERATOR");
        call("GET", MODE, token, null).andExpect(jsonPath("$.mode").value("MEMBER"))
            .andExpect(jsonPath("$.availableModes").value(Matchers.contains("MEMBER", "TRAINER", "ADMIN")))
            .andExpect(jsonPath("$.accountRole").value("MEMBER"))
            .andExpect(jsonPath("$.access.operator").value(true))
            .andExpect(jsonPath("$.access.admin").value(false))
            .andExpect(jsonPath("$.access.trainer").value(false));

        String another = login(operator);
        call("PUT", MODE, another, "{\"mode\":\"ADMIN\"}").andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("MFA_REQUIRED"));
        call("PUT", MODE, another, "{\"mode\":\"TRAINER\"}").andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("MODE_NOT_ALLOWED"));
        call("POST", AUTH + "challenge", another, codeBody(app.next())).andExpect(status().isOk());
        call("PUT", MODE, another, "{\"mode\":\"ADMIN\"}").andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value("ADMIN")).andExpect(jsonPath("$.accountRole").value("MEMBER"));
        // MFA 를 확인한 것과 화면을 고른 것은 같은 행에 따로 남는다.
        assertThat(allowed("operatorGuard", another, operator.userId())).isTrue();

        jdbc.update("UPDATE auth_login_states SET mfa_verified_at = ? WHERE user_id = ?",
            ago(Duration.ofHours(9)), operator.userId());
        call("GET", MODE, another, null).andExpect(jsonPath("$.mode").value("MEMBER"));
    }

    // ---------------------------------------------------------------- 탈퇴 정리

    @Test
    void purgingAWithdrawnDelegateKeepsOnlyAnAnonymousHistory() throws Exception {
        Person delegate = person();
        grant(delegate, login(delegate), "RESEARCHER");
        int history = count("delegation_audit");
        LocalDateTime longAgo = LocalDateTime.now().minusDays(40);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?", longAgo, delegate.userId());

        // 정리하기 전에도 목록이 깨지지 않고, 권한은 이미 끝나 있다.
        call("GET", ADMIN, ownerToken, null).andExpect(status().isOk())
            .andExpect(jsonPath("$.grants[?(@.accountId == '" + delegate.userId() + "')].active").value(false));

        assertThat(purger.purgeUser(delegate.userId(), LocalDateTime.now().minusDays(30))).containsEntry("user_profiles", 1);
        for (String table : List.of("delegation_grants", "delegation_mfa", "auth_login_states")) {
            assertThat(count(table, "user_id", delegate.userId())).as(table).isZero();
        }
        assertThat(count("delegation_audit")).isEqualTo(history);
        assertThat(actions(delegate)).isEmpty();
    }

    // ---------------------------------------------------------------- helpers

    private void assertNothing(Person person, String token) throws Exception {
        assertThat(allowed("researchGuard", token, person.userId())).isFalse();
        assertThat(allowed("operatorGuard", token, person.userId())).isFalse();
        call("GET", MODE, token, null).andExpect(status().isOk()).andExpect(jsonPath("$.grants").isEmpty())
            .andExpect(jsonPath("$.mfa.required").value(false)).andExpect(jsonPath("$.mfa.verified").value(false))
            .andExpect(jsonPath("$.access.operator").value(false)).andExpect(jsonPath("$.access.research").value(false));
    }

    private void assertMismatch(String invite, String token) throws Exception {
        for (String step : List.of("enroll", "activate")) {
            call("POST", AUTH + step, token, activateBody(invite, "000000")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVITE_EMAIL_MISMATCH"));
        }
    }

    private void assertInvalid(String invite, String token, int status, String code) throws Exception {
        for (ResultActions result : List.of(call("POST", PREVIEW, null, tokenBody(invite)),
            call("POST", AUTH + "enroll", token, tokenBody(invite)),
            call("POST", AUTH + "activate", token, activateBody(invite, "000000")))) {
            result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
        }
    }

    /** 고를 수 있는 화면을 모두 골라 보고, 나머지는 거절되며, 계정은 그대로인지 본다. */
    private void assertModes(Person person, String token, String own, List<String> available, boolean trainerAccess)
        throws Exception {
        Map<String, Object> before = account(person);
        call("GET", MODE, token, null).andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value(own)).andExpect(jsonPath("$.accountRole").value(own))
            .andExpect(jsonPath("$.availableModes").value(Matchers.is(available)))
            .andExpect(jsonPath("$.access.trainer").value(trainerAccess))
            .andExpect(jsonPath("$.access.admin").value("ADMIN".equals(own)));
        for (String mode : List.of("ADMIN", "TRAINER", "MEMBER")) {
            ResultActions result = call("PUT", MODE, token, "{\"mode\":\"" + mode + "\"}");
            if (available.contains(mode)) {
                result.andExpect(status().isOk()).andExpect(jsonPath("$.mode").value(mode));
            } else {
                result.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MODE_NOT_ALLOWED"));
            }
        }
        assertThat(account(person)).isEqualTo(before);
    }

    /** 초대부터 활성화까지. 이 사람에게 유효한 권한이 없을 때 쓴다. */
    private Authenticator grant(Person person, String token, String type) throws Exception {
        String invite = invite(person.email(), type);
        Authenticator app = enroll(token, invite);
        call("POST", AUTH + "activate", token, activateBody(invite, app.next())).andExpect(status().isOk());
        return app;
    }

    /** 이미 쓰는 인증 앱으로 권한을 하나 더 받는다. */
    private void grantAgain(Person person, String token, Authenticator app, String type) throws Exception {
        String invite = invite(person.email(), type);
        call("POST", AUTH + "activate", token, activateBody(invite, app.next())).andExpect(status().isOk());
    }

    private String invite(String email, String type) throws Exception {
        String body = call("POST", ADMIN + "/invites", ownerToken,
            "{\"email\":\"" + email + "\",\"grantType\":\"" + type + "\"}").andExpect(status().isCreated())
            .andExpect(content().string(Matchers.not(Matchers.containsString(email))))
            .andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.inviteToken");
        assertThat(token).matches("[0-9a-f]{64}");
        return token;
    }

    private String inviteId(String token) {
        return jdbc.queryForObject("SELECT invite_id FROM delegation_invites WHERE token_hash = ?", String.class,
            DelegationSecrets.hash(token));
    }

    private String grantId(Person person, String type) {
        return jdbc.queryForObject("SELECT grant_id FROM delegation_grants WHERE user_id = ? AND grant_type = ?",
            String.class, person.userId(), type);
    }

    private Authenticator enroll(String token, String invite) throws Exception {
        String body = call("POST", AUTH + "enroll", token, tokenBody(invite)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        return new Authenticator(JsonPath.read(body, "$.secret"));
    }

    /** 이 토큰으로 온 요청 안에서 다른 모듈이 문에 물어본 결과. */
    private boolean allowed(String guard, String token, String userId) {
        SecurityContextHolder.getContext().setAuthentication(tokens.getAuthentication(token));
        try {
            return "researchGuard".equals(guard) ? researchGuard.allowed(userId) : operatorGuard.allowed(userId);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Person person() {
        return person("k-" + UUID.randomUUID());
    }

    private Person person(String subject) {
        return person(subject, UUID.randomUUID() + "@fitcore.test");
    }

    /** 카카오 로그인에 메일함을 확인한 이메일 로그인(V40)까지 연결한 사람. */
    private Person person(String subject, String email) {
        Person person = unverified(subject, email);
        verifyEmail(person, email);
        return person;
    }

    /** 이메일은 소셜 제공자가 알려 준 값일 뿐이고 메일함은 확인하지 않은 사람. */
    private Person unverified(String subject, String email) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(email)
            .nickname("n-" + UUID.randomUUID()).status(UserStatus.ACTIVE).build()).getUserId();
        String socialId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialId, userId, subject);
        return new Person(userId, socialId, email);
    }

    private void verifyEmail(Person person, String email) {
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'email', ?)",
            UUID.randomUUID().toString(), person.userId(), email);
    }

    /** 부를 때마다 새 소셜 로그인이다. */
    private String login(Person person) {
        UserProfileEntity user = users.findById(person.userId()).orElseThrow();
        return tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), person.socialId()), null, List.of()), null);
    }

    private Map<String, Object> account(Person person) {
        return jdbc.queryForMap("SELECT role, account_role, status, access_epoch, min_token_epoch FROM user_profiles"
            + " WHERE user_id = ?", person.userId());
    }

    /** 최근 것부터. */
    private List<String> actions(Person target) {
        return jdbc.queryForList("SELECT audit_action FROM delegation_audit WHERE target_user_id = ? ORDER BY audit_id DESC",
            String.class, target.userId());
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private int count(String table, String column, String value) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
    }

    private static LocalDateTime ago(Duration age) {
        // DATETIME(6) rounds a higher precision value up on some clocks. Keep an expiry at now in the past.
        return LocalDateTime.now(ZoneOffset.UTC).minus(age).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    private static LocalDateTime time(Map<String, Object> row, String column) {
        return ((java.sql.Timestamp) row.get(column)).toLocalDateTime();
    }

    private static String tokenBody(String invite) {
        return "{\"inviteToken\":\"" + invite + "\"}";
    }

    private static String codeBody(String code) {
        return "{\"code\":\"" + code + "\"}";
    }

    private static String activateBody(String invite, String code) {
        return "{\"inviteToken\":\"" + invite + "\",\"code\":\"" + code + "\"}";
    }

    private ResultActions call(String method, String path, String token, String body) throws Exception {
        return mockMvc.perform(build(method, path, token, body));
    }

    private static MockHttpServletRequestBuilder build(String method, String path, String token, String body) {
        MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(method), path);
        if (token != null) {
            request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
        }
        return body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
