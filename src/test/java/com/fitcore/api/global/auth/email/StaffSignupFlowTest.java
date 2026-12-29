package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.DelegationService;
import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;

/**
 * 소유자가 보낸 운영자·연구자 초대(V41)의 토큰으로 하는 이메일 가입과, 같은 토큰으로 이어서 하는 활성화. 실제 필터, 서비스, DB 를
 * 거친다. 모든 식별자는 합성 값이다.
 */
@TestPropertySource(properties = {
    "fit.trainer.enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + StaffSignupFlowTest.OWNER})
class StaffSignupFlowTest extends EmailAuthTestSupport {
    static final String OWNER = "Synthetic-Owner-Staff-Signup";
    private static final String ADMIN = "/api/v1/admin/delegation/invites";
    private static final String DELEGATION = "/api/v1/auth/delegation/";
    private static final String REFUSED = "403 INVITATION_INVALID";
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    @Autowired
    private DelegationService delegation;
    @Autowired
    private MasterBootstrapService master;
    @Autowired
    private SocialAccountRepository socials;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private EmailChallengeStore challenges;
    @Autowired
    private EmailAuthLimiter limiter;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private Account owner;
    private String ownerToken;

    @BeforeEach
    void signInOwner() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", OWNER);
        owner = socialAccount("kakao", OWNER, newEmail(), 0);
        master.onVerifiedLogin(socials.findById(owner.socialId()).orElseThrow());
        ownerToken = tokenFor(owner.userId(), owner.socialId());
    }

    @AfterEach
    void restoreClock() {
        ReflectionClock.restore(limiter);
    }

    // ---------------------------------------------------------------- 가입에서 권한까지

    @ParameterizedTest
    @ValueSource(strings = {"OPERATOR", "RESEARCHER"})
    void theTokenMakesAPlainAccountAndTheSameTokenGivesTheGrantOnlyAfterMfa(String type) throws Exception {
        String email = "staff." + newEmail();
        String token = invite(email.toUpperCase(), type);

        Challenge challenge = challenge(SIGNUP, email, null);
        assertThat(signedUp(token)).isFalse(); // 메일함을 확인하기 전에는 아무것도 바뀌지 않는다.
        Reply created = completeSignup(challenge, token);
        assertThat(created.outcome()).isEqualTo("201");
        String userId = ownerOf("email", email);
        String login = exchange(created.text("loginCode")).access();

        assertThat(jdbc.queryForMap("SELECT email, role, account_role, status, access_epoch FROM user_profiles"
            + " WHERE user_id = ?", userId)).containsEntry("email", email).containsEntry("role", "ROLE_USER")
            .containsEntry("account_role", "MEMBER").containsEntry("status", "ACTIVE").containsEntry("access_epoch", 0L);
        assertThat(jdbc.queryForObject("SELECT signup_user_id FROM delegation_invites WHERE token_hash = ?",
            String.class, hash(token))).isEqualTo(userId);
        assertNoGrant(userId, login);

        Reply enrolled = delegation("enroll", token, null, login);
        assertThat(enrolled.outcome()).isEqualTo("200");
        assertThat(enrolled.text("otpauthUri")).contains("FitCore%3A").doesNotContain(email);
        assertThat(delegation("activate", token, "wrong!", login).outcome()).isEqualTo("400 C001");
        assertNoGrant(userId, login);

        Reply activated = delegation("activate", token, totp(enrolled.text("secret")), login);
        assertThat(activated.outcome()).isEqualTo("200");
        assertThat(activated.text("grantType")).isEqualTo(type);
        assertThat(jdbc.queryForList("SELECT grant_type FROM delegation_grants WHERE user_id = ?", String.class, userId))
            .containsExactly(type);
        assertThat(delegation("enroll", token, null, login).outcome()).isEqualTo("404 INVITE_INVALID");
        Challenge other = challenge(SIGNUP, newEmail(), null);
        assertThat(completeSignup(other, token).outcome()).isEqualTo(REFUSED);
    }

    @Test
    void theTokenWorksOnlyForExactlyTheNominatedMailbox() throws Exception {
        String name = UUID.randomUUID().toString();
        String nominated = "staff." + name + "@fitcore.test";
        String token = invite(nominated, "OPERATOR");

        for (String other : List.of(newEmail(), "staff" + name + "@fitcore.test", "staff." + name + "+x@fitcore.test",
            "staff." + name + "@fitcore.test.example.test")) {
            Challenge challenge = challenge(SIGNUP, other, null);
            Reply refused = completeSignup(challenge, token);
            assertThat(refused.outcome()).as(other).isEqualTo(REFUSED);
            assertThat(refused.raw().getContentAsString()).doesNotContain(token, nominated);
            assertThat(accountsWith(other)).isZero();
            assertThat(ownerOf("email", other)).isNull();
        }

        assertThat(signedUp(token)).isFalse();
        assertThat(completeSignup(challenge(SIGNUP, nominated, null), token).status()).isEqualTo(201);
    }

    /** 이유는 알리지 않는다. 가입 코드는 남아 있어 일반 초대로 이어서 가입할 수 있다. */
    @ParameterizedTest
    @ValueSource(strings = {"expired", "cancelled", "replaced", "owner demoted", "owner suspended", "another owner",
        "uppercase", "unknown"})
    void anUnusableTokenLeavesNoAccount(String reason) throws Exception {
        String email = newEmail();
        String token = invite(email, "RESEARCHER");
        Challenge challenge = challenge(SIGNUP, email, null);
        String sent = token;
        switch (reason) {
            case "expired" -> jdbc.update("UPDATE delegation_invites SET expires_at = ? WHERE token_hash = ?",
                LocalDateTime.now(ZoneOffset.UTC), hash(token));
            case "cancelled" -> assertThat(send(delete(ADMIN + "/" + jdbc.queryForObject(
                "SELECT invite_id FROM delegation_invites WHERE token_hash = ?", String.class, hash(token))), ownerToken)
                .status()).isEqualTo(204);
            case "replaced" -> invite(email, "RESEARCHER");
            case "owner demoted" ->
                jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", owner.userId());
            case "owner suspended" ->
                jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", owner.userId());
            case "another owner" -> signInOwner();
            case "uppercase" -> sent = token.toUpperCase();
            default -> sent = "0".repeat(64);
        }

        assertThat(completeSignup(challenge, sent).outcome()).isEqualTo(REFUSED);

        assertThat(accountsWith(email)).isZero();
        assertThat(ownerOf("email", email)).isNull();
        assertThat(count("SELECT COUNT(*) FROM delegation_invites WHERE token_hash = ? AND signed_up_at IS NOT NULL",
            hash(token))).isZero();
        String ordinary = newInvitation();
        assertThat(completeSignup(challenge, ordinary).status()).isEqualTo(201);
        assertThat(claimedBy(ordinary)).isEqualTo(ownerOf("email", email));
    }

    // ---------------------------------------------------------------- 한 번만

    /** 탈퇴하면 주소는 다시 쓸 수 있지만 토큰은 아니다. 새 계정이 메일함을 확인했어도 예전 초대를 잇지 못한다. */
    @Test
    void theTokenSignsUpOnceEvenAfterTheAccountIsWithdrawnAndPurged() throws Exception {
        String email = newEmail();
        String token = invite(email, "OPERATOR");
        String first = signUp(email, token);
        String firstId = ownerOf("email", email);
        assertThat(delegation("enroll", token, null, first).outcome()).isEqualTo("200");
        assertThat(send(delete("/api/profile/me"), first).status()).isBetween(200, 204);

        ReflectionClock.advance(limiter);
        Challenge again = challenge(SIGNUP, email, null);
        assertThat(completeSignup(again, token).outcome()).isEqualTo(REFUSED);
        assertThat(accountsWith(email)).isZero();
        String second = exchange(completeSignup(again, newInvitation()).text("loginCode")).access();
        String secondId = ownerOf("email", email);
        assertThat(secondId).isNotEqualTo(firstId);

        for (boolean purged : new boolean[] {false, true}) {
            if (purged) {
                assertThat(purger.purgeUser(firstId, LocalDateTime.now().plusDays(1))).containsEntry("user_profiles", 1);
                assertThat(jdbc.queryForMap("SELECT signed_up_at, signup_user_id FROM delegation_invites"
                    + " WHERE token_hash = ?", hash(token))).containsEntry("signup_user_id", null)
                    .doesNotContainEntry("signed_up_at", null);
            }
            for (String step : List.of("enroll", "activate")) {
                assertThat(delegation(step, token, "000000", second).outcome()).isEqualTo("404 INVITE_INVALID");
            }
            assertNoGrant(secondId, second);
        }
    }

    @Test
    void simultaneousSignupsUseTheTokenOnce() throws Exception {
        String email = newEmail();
        String token = invite(email, "OPERATOR");
        Challenge challenge = challenge(SIGNUP, email, null);
        CyclicBarrier start = new CyclicBarrier(2);
        List<Integer> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return completeSignup(challenge, token).status();
                }));
            }
            for (Future<Integer> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        }
        assertThat(results).containsOnlyOnce(201);
        assertThat(accountsWith(email)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT signup_user_id FROM delegation_invites WHERE token_hash = ?",
            String.class, hash(token))).isEqualTo(ownerOf("email", email));
    }

    /** 가입 트랜잭션 밖에서는 쓸 수 없고, 가입이 되돌아가면 초대도 쓰지 않은 것이 된다. */
    @Test
    void theClaimIsPartOfTheSignupTransactionAndWorksOnce() throws Exception {
        String email = newEmail();
        String token = invite(email, "OPERATOR");
        String userId = emailAccount(email, 0).userId();

        assertThatThrownBy(() -> delegation.claimAtSignup(token, userId))
            .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(claim(token, userId, true)).isTrue();
        assertThat(signedUp(token)).isFalse();

        assertThat(claim(token, userId, false)).isTrue();
        assertThat(signedUp(token)).isTrue();
        assertThat(claim(token, userId, false)).isFalse();
        // 확인된 이메일 로그인이 없는 계정은 이 메서드로도 초대를 쓸 수 없다.
        String address = newEmail();
        String another = invite(address, "OPERATOR");
        Account social = socialAccount("google", newSubject(), address, 0);
        assertThat(claim(another, social.userId(), false)).isFalse();
        assertThat(signedUp(another)).isFalse();
    }

    private boolean claim(String token, String userId, boolean undo) {
        Boolean claimed = new TransactionTemplate(transactionManager).execute(status -> {
            if (undo) {
                status.setRollbackOnly();
            }
            return delegation.claimAtSignup(token, userId);
        });
        return claimed;
    }

    // ---------------------------------------------------------------- 이메일의 주인

    @Test
    void anUnverifiedProfileEmailNeedsTheMailboxBeforeItCanUseTheToken() throws Exception {
        String email = newEmail();
        Account social = socialAccount("google", newSubject(), email, 0);
        String token = invite(email, "RESEARCHER");

        assertThat(delegation("enroll", token, null, social.token()).outcome()).isEqualTo("403 INVITE_EMAIL_MISMATCH");
        // 가입된 주소에는 코드를 보내지 않는다. 코드를 알았다고 해도 계정이 하나 더 생기지 않는다.
        EmailChallengeStore.Issued issued = challenges.issue(EmailChallengeStore.Purpose.SIGNUP, email);
        assertThat(completeSignup(new Challenge(issued.challengeId(), issued.code()), token).outcome())
            .isEqualTo("409 EMAIL_ALREADY_REGISTERED");
        assertThat(signedUp(token)).isFalse();

        assertThat(setPassword("/link/confirm", challenge(LINK, email, social.token()), PASSWORD, social.token())
            .outcome()).isEqualTo("204");
        Reply enrolled = delegation("enroll", token, null, social.token());
        assertThat(enrolled.outcome()).isEqualTo("200");
        assertThat(delegation("activate", token, totp(enrolled.text("secret")), social.token()).outcome())
            .isEqualTo("200");

        String another = invite(email, "OPERATOR");
        assertThat(unlink(social.token()).outcome()).isEqualTo("204");
        assertThat(delegation("enroll", another, null, social.token()).outcome()).isEqualTo("403 INVITE_EMAIL_MISMATCH");
    }

    /** 가입한 다음 이메일 로그인을 다른 계정으로 옮기면 초대는 따라가지 않는다. 소유자가 다시 초대해야 한다. */
    @Test
    void theTokenStaysWithTheAccountItSignedUp() throws Exception {
        Account older = socialAccount("naver", 10);
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date)"
            + " VALUES (RANDOM_UUID(), ?, CURRENT_DATE)", older.userId());
        String email = newEmail();
        String token = invite(email, "OPERATOR");
        signUp(email, token);
        assertThat(setPassword("/link/confirm", challenge(LINK, email, older.token()), NEW_PASSWORD, older.token())
            .outcome()).isEqualTo("204");
        assertThat(ownerOf("email", email)).isEqualTo(older.userId());

        assertThat(delegation("enroll", token, null, older.token()).outcome()).isEqualTo("404 INVITE_INVALID");
        assertNoGrant(older.userId(), older.token());

        String renewed = invite(email, "OPERATOR");
        assertThat(delegation("enroll", renewed, null, older.token()).outcome()).isEqualTo("200");
        assertThat(count("SELECT COUNT(*) FROM workout_sessions WHERE user_id = ?", older.userId())).isEqualTo(1);
    }

    // ---------------------------------------------------------------- helpers

    private String invite(String email, String type) throws Exception {
        Reply created = send(post(ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("email", email, "grantType", type))), ownerToken);
        assertThat(created.outcome()).isEqualTo("201");
        assertThat(created.text("inviteToken")).matches("[0-9a-f]{64}");
        return created.text("inviteToken");
    }

    /** @return 가입한 로그인의 액세스 토큰 */
    private String signUp(String email, String token) throws Exception {
        Reply created = completeSignup(challenge(SIGNUP, email, null), token);
        assertThat(created.outcome()).isEqualTo("201");
        return exchange(created.text("loginCode")).access();
    }

    /** @param code activate 에서만 본다. */
    private Reply delegation(String step, String token, String code, String login) throws Exception {
        Map<String, String> body = code == null ? Map.of("inviteToken", token) : Map.of("inviteToken", token, "code", code);
        return send(post(DELEGATION + step).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body)), login);
    }

    private void assertNoGrant(String userId, String login) throws Exception {
        assertThat(count("SELECT COUNT(*) FROM delegation_grants WHERE user_id = ?", userId)).isZero();
        Reply mode = send(get("/api/v1/auth/mode"), login);
        assertThat(mode.outcome()).isEqualTo("200");
        assertThat(mode.body().path("grants")).isEmpty();
        assertThat(mode.body().path("access").path("operator").asBoolean()).isFalse();
        assertThat(mode.body().path("access").path("research").asBoolean()).isFalse();
    }

    private boolean signedUp(String token) throws Exception {
        return jdbc.queryForObject("SELECT signed_up_at IS NOT NULL FROM delegation_invites WHERE token_hash = ?",
            Boolean.class, hash(token));
    }

    private static String hash(String token) throws Exception {
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
    }

    /** RFC 6238 의 지금 코드. 서버의 구현을 빌리지 않는다. */
    private static String totp(String base32) throws Exception {
        StringBuilder digits = new StringBuilder();
        base32.chars().forEach(letter -> digits.append(Character.forDigit(BASE32.indexOf(letter), 32)));
        byte[] number = new BigInteger(digits.toString(), 32).toByteArray();
        byte[] secret = new byte[20];
        int length = Math.min(number.length, secret.length); // 앞에 붙은 부호 바이트는 버린다.
        System.arraycopy(number, number.length - length, secret, secret.length - length, length);

        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret, "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(Instant.now().getEpochSecond() / 30).array());
        int offset = hash[hash.length - 1] & 0x0f;
        int code = ByteBuffer.wrap(hash, offset, Integer.BYTES).getInt() & 0x7fffffff;
        return "%06d".formatted(code % 1_000_000);
    }
}
