package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;

import com.fitcore.api.domain.trainer.account.DelegationService;
import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.invitation.SignupInvitationException;
import com.fitcore.api.global.auth.invitation.SignupInvitations;
import com.fitcore.api.global.auth.proof.LoginProofStore;
import com.fitcore.api.infrastructure.mail.TransactionalMail.Message;

@ExtendWith(OutputCaptureExtension.class)
class EmailAuthFlowTest extends EmailAuthTestSupport {
    private static final String LOGIN_CODE = "[A-Za-z0-9_-]{43}";

    @Autowired
    private LoggingSystem logging;
    @Autowired
    private EmailChallengeStore challenges;
    @Autowired
    private EmailCredentialStore credentials;
    @Autowired
    private EmailPasswords passwords;
    @Autowired
    private EmailNotifier notifier;
    @Autowired
    private EmailAuthLimiter limiter;
    @Autowired
    private DelegationService delegation;
    @Autowired
    private OwnerLinkService links;
    @Autowired
    private LoginProofStore loginProofs;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void restoreClock() {
        ReflectionClock.restore(limiter);
    }

    // ---------------------------------------------------------------- 가입

    @Test
    void aVerifiedEmailAndAnInvitationMakeOneAccountThatUsesTheExistingSessionExchange() throws Exception {
        String email = newEmail();
        String invitation = newInvitation();

        Reply started = call("/signup/start", Map.of("email", "  " + email.toUpperCase() + " "));
        assertThat(started.status()).isEqualTo(202);
        assertThat(json.convertValue(started.body(), Map.class)).containsOnlyKeys("challengeId", "expiresIn", "resendAfter")
            .containsEntry("expiresIn", 600).containsEntry("resendAfter", 60);
        assertThat(started.text("challengeId")).matches("[0-9a-f]{32}");
        assertThat(accountsWith(email)).isZero(); // 메일함을 확인하기 전에는 계정이 없다.
        String code = codeIn(nextMail(email));

        // 사람이 옮겨 적은 표기도 받는다.
        String typed = code.substring(0, 4).toLowerCase() + " - " + code.substring(4).toLowerCase();
        Reply created = call("/signup/complete", Map.of("challengeId", started.text("challengeId"), "code", typed,
            "password", PASSWORD, "invitationCode", " " + invitation + " ", "name", " Synthetic "));

        assertThat(created.status()).isEqualTo(201);
        assertThat(json.convertValue(created.body(), Map.class)).containsOnlyKeys("loginCode");
        assertThat(created.text("loginCode")).matches(LOGIN_CODE);
        String userId = ownerOf("email", email);
        assertThat(claimedBy(invitation)).isNotNull().isEqualTo(userId);
        assertThat(jdbc.queryForMap("SELECT email, name, role, account_role, status FROM user_profiles WHERE user_id = ?",
            userId)).containsEntry("email", email).containsEntry("name", "Synthetic").containsEntry("role", "ROLE_USER")
            .containsEntry("account_role", "MEMBER").containsEntry("status", "ACTIVE");
        assertThat(jdbc.queryForObject("SELECT password_hash FROM email_credentials WHERE social_account_id = ?",
            String.class, socialId("email", email))).startsWith("{bcrypt}$2").doesNotContain(PASSWORD);

        Session session = exchange(created.text("loginCode"));
        Reply profile = me(session.access());
        assertThat(profile.status()).isEqualTo(200);
        assertThat(profile.body().path("linkedProviders").toString()).isEqualTo("[\"email\"]");
        assertThat(refresh(session)).isEqualTo("200");
        assertThat(send(get(API + "/link"), session.access()).text("email")).isEqualTo(email);

        Reply again = login(email.toUpperCase(), PASSWORD);
        assertThat(again.status()).isEqualTo(200);
        assertThat(me(exchange(again.text("loginCode")).access()).status()).isEqualTo(200);
        assertThat(accountsWith(email)).isEqualTo(1);
    }

    @Test
    void signupWithoutAnUnusedInvitationLeavesNothingAndTheSameCodeCanBeSentAgain() throws Exception {
        String email = newEmail();
        String used = newInvitation();
        String good = newInvitation();
        assertThat(completeSignup(challenge(SIGNUP, newEmail(), null), used).status()).isEqualTo(201);
        String usedBy = claimedBy(used);
        Challenge challenge = challenge(SIGNUP, email, null);

        Reply missing = call("/signup/complete",
            Map.of("challengeId", challenge.id(), "code", challenge.code(), "password", PASSWORD));
        assertThat(missing.outcome()).isEqualTo("403 INVITATION_REQUIRED");
        assertThat(completeSignup(challenge, "  ").outcome()).isEqualTo("403 INVITATION_REQUIRED");
        for (String refused : List.of("unknown", used, "x".repeat(129), "line\nbreak")) {
            Reply reply = completeSignup(challenge, refused);
            assertThat(reply.outcome()).isEqualTo("403 INVITATION_INVALID");
            assertThat(reply.raw().getContentAsString()).doesNotContain(refused);
        }
        assertThat(claimedBy(used)).isEqualTo(usedBy);
        assertThat(accountsWith(email)).isZero();
        assertThat(ownerOf("email", email)).isNull();

        assertThat(completeSignup(challenge, good).status()).isEqualTo(201);
        assertThat(claimedBy(good)).isEqualTo(ownerOf("email", email));
    }

    static Stream<Arguments> invitationFailures() {
        return Stream.of(Arguments.of(new IllegalStateException("synthetic"), "403 INVITATION_INVALID"),
            Arguments.of(new DataIntegrityViolationException("synthetic"), "403 INVITATION_INVALID"),
            Arguments.of(new CannotAcquireLockException("synthetic"), "409 AUTH_BUSY"),
            Arguments.of(new DataAccessResourceFailureException("synthetic"), "503 INVITATION_UNAVAILABLE"));
    }

    @ParameterizedTest
    @MethodSource("invitationFailures")
    void theInvitationTheUserAndTheLoginAreSavedTogetherOrNotAtAll(RuntimeException failure, String outcome)
        throws Exception {
        String email = newEmail();
        String invitation = newInvitation();
        Challenge challenge = challenge(SIGNUP, email, null);
        int hashes = count("SELECT COUNT(*) FROM email_credentials");

        invitations().failure = failure;
        assertThat(completeSignup(challenge, invitation).outcome()).isEqualTo(outcome);

        assertThat(claimedBy(invitation)).isNull();
        assertThat(accountsWith(email)).isZero();
        assertThat(ownerOf("email", email)).isNull();
        assertThat(count("SELECT COUNT(*) FROM email_credentials")).isEqualTo(hashes);
        invitations().failure = null;
        assertThat(completeSignup(challenge, invitation).status()).isEqualTo(201);
    }

    /** 초대 모듈이 아직 없는 서버. 메일도 보내지 않고, 이미 받은 코드로도 가입할 수 없다. */
    @Test
    void withoutTheInvitationModuleNobodyCanSignUp() throws Exception {
        String email = newEmail();
        Challenge challenge = challenge(SIGNUP, email, null);
        try (GenericApplicationContext empty = new GenericApplicationContext()) {
            empty.refresh();
            EmailAuthService service = new EmailAuthService(challenges, credentials, passwords, notifier, limiter,
                new SignupInvitations(empty), delegation, links, users, tokens, loginProofs, transactionManager);
            String other = newEmail();

            for (Callable<String> signup : List.<Callable<String>>of(() -> service.startSignup(other, client),
                () -> service.completeSignup(challenge.id(), challenge.code(), PASSWORD, "any", null, client))) {
                assertThatThrownBy(signup::call).isInstanceOfSatisfying(SignupInvitationException.class,
                    e -> assertThat(e.getCode()).isEqualTo("INVITATION_UNAVAILABLE"));
            }
            assertNoMail(other);
        }
        assertThat(accountsWith(email)).isZero();
        assertThat(ownerOf("email", email)).isNull();
    }

    @Test
    void theAnswerNeverSaysWhetherAnAddressHasAnAccount() throws Exception {
        String emailLogin = newEmail();
        emailAccount(emailLogin, 0);
        String socialOnly = newEmail();
        Account social = socialAccount("kakao", newSubject(), socialOnly, 0);
        String unknown = newEmail();

        for (String path : List.of(SIGNUP, FORGOT)) {
            client = UUID.randomUUID().toString();
            List<Reply> replies = new ArrayList<>();
            for (String email : List.of(emailLogin, socialOnly, unknown)) {
                // 가입에 쓴 한도와 겹치지 않게 1분을 비운 것으로 한다.
                ReflectionClock.advance(limiter);
                replies.add(call(path, Map.of("email", email)));
            }
            assertThat(replies).allSatisfy(reply -> {
                assertThat(reply.status()).isEqualTo(202);
                assertThat(reply.text("challengeId")).matches("[0-9a-f]{32}");
                assertThat(reply.body().size()).isEqualTo(3);
            });
            Message toLogin = nextMail(emailLogin);
            Message toSocial = nextMail(socialOnly);
            assertThat(toSocial.subject()).contains("이미 가입된");
            assertThat(toSocial.text()).doesNotContainPattern("[2-9A-Z]{4}-[2-9A-Z]{4}");
            if (path.equals(SIGNUP)) {
                assertThat(toLogin).isEqualTo(new Message(emailLogin, toSocial.subject(), toSocial.text()));
                assertThat(codeIn(nextMail(unknown))).hasSize(8);
            } else {
                assertThat(codeIn(toLogin)).hasSize(8);
                assertNoMail(unknown);
            }
        }
        assertThat(me(social.token()).status()).isEqualTo(200);
    }

    @Test
    void anAddressRegisteredWhileTheCodeWasOnItsWayIsNotTakenOver() throws Exception {
        String email = newEmail();
        String invitation = newInvitation();
        Challenge challenge = challenge(SIGNUP, email, null);
        Account registered = socialAccount("google", newSubject(), email, 0);

        assertThat(completeSignup(challenge, invitation).outcome()).isEqualTo("409 EMAIL_ALREADY_REGISTERED");

        assertThat(claimedBy(invitation)).isNull();
        assertThat(accountsWith(email)).isEqualTo(1);
        assertThat(ownerOf("email", email)).isNull();
        assertThat(me(registered.token()).status()).isEqualTo(200);
    }

    @Test
    void simultaneousSignupsMakeOneAccountAndUseOneInvitation() throws Exception {
        String email = newEmail();
        String first = newInvitation();
        String second = newInvitation();
        Challenge challenge = challenge(SIGNUP, email, null);

        assertThat(inParallel(() -> completeSignup(challenge, first).status(),
            () -> completeSignup(challenge, second).status())).containsOnlyOnce(201);
        assertThat(accountsWith(email)).isEqualTo(1);
        assertThat(Stream.of(first, second).map(this::claimedBy).filter(ownerOf("email", email)::equals)).hasSize(1);
        assertThat(Stream.of(first, second).map(this::claimedBy).filter(Objects::isNull)).hasSize(1);

        String shared = newInvitation();
        String one = newEmail();
        String two = newEmail();
        Challenge forOne = challenge(SIGNUP, one, null);
        Challenge forTwo = challenge(SIGNUP, two, null);
        assertThat(inParallel(() -> completeSignup(forOne, shared).status(),
            () -> completeSignup(forTwo, shared).status())).containsOnlyOnce(201);
        assertThat(accountsWith(one) + accountsWith(two)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 코드와 비밀번호

    @Test
    void aCodeWorksOnceInTimeForItsOwnPurposeAndForTenTries() throws Exception {
        String email = newEmail();
        String invitation = newInvitation();
        Challenge challenge = challenge(SIGNUP, email, null);
        Challenge other = challenge(SIGNUP, newEmail(), null);

        assertThat(setPassword("/password/reset", challenge, PASSWORD, null).outcome()).isEqualTo("400 CODE_INVALID");
        assertThat(completeSignup(new Challenge(other.id(), challenge.code()), invitation).outcome())
            .isEqualTo("400 CODE_INVALID");
        assertThat(completeSignup(new Challenge("0".repeat(32), challenge.code()), invitation).outcome())
            .isEqualTo("400 CODE_INVALID");
        assertThat(call("/signup/complete", Map.of("password", PASSWORD, "invitationCode", invitation)).outcome())
            .isEqualTo("400 CODE_INVALID");
        for (int i = 0; i < 9; i++) {
            assertThat(completeSignup(new Challenge(challenge.id(), "22222222"), invitation).outcome())
                .isEqualTo("400 CODE_INVALID");
        }
        assertThat(completeSignup(challenge, invitation).status()).isEqualTo(201); // 열 번째
        assertThat(completeSignup(challenge, newInvitation()).outcome()).isEqualTo("400 CODE_INVALID");

        String guessedEmail = newEmail();
        Challenge guessed = challenge(SIGNUP, guessedEmail, null);
        for (int i = 0; i < 10; i++) {
            completeSignup(new Challenge(guessed.id(), "22222222"), "any");
        }
        assertThat(completeSignup(guessed, newInvitation()).outcome()).isEqualTo("400 CODE_INVALID");

        String lateEmail = newEmail();
        Challenge late = challenge(SIGNUP, lateEmail, null);
        jdbc.update("UPDATE email_challenges SET expires_at = ? WHERE challenge_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1), late.id());
        assertThat(completeSignup(late, newInvitation()).outcome()).isEqualTo("400 CODE_INVALID");
        challenges.deleteExpired();
        assertThat(count("SELECT COUNT(*) FROM email_challenges WHERE challenge_id = ?", late.id())).isZero();
        assertThat(accountsWith(guessedEmail) + accountsWith(lateEmail)).isZero();
    }

    @Test
    void theDatabaseHasNeitherTheCodeNorThePassword() throws Exception {
        String email = newEmail();
        Challenge challenge = challenge(SIGNUP, email, null);
        assertThat(jdbc.queryForMap("SELECT * FROM email_challenges WHERE challenge_id = ?", challenge.id()).toString())
            .contains(email).doesNotContain(challenge.code());
        completeSignup(challenge, newInvitation());
        assertThat(jdbc.queryForList("SELECT * FROM email_credentials").toString()).doesNotContain(PASSWORD);
        assertThat(count("SELECT COUNT(*) FROM email_challenges WHERE email = ?", email)).isZero();
    }

    @Test
    void aWeakPasswordIsRefusedAndTheCodeStays() throws Exception {
        String email = newEmail();
        Challenge challenge = challenge(SIGNUP, email, null);
        String invitation = newInvitation();
        for (String weak : List.of("", "short 123", "aaaaaaaaaaaa", email, "가".repeat(25), "p".repeat(36) + "q".repeat(37))) {
            assertThat(call("/signup/complete", Map.of("challengeId", challenge.id(), "code", challenge.code(),
                "password", weak, "invitationCode", invitation)).outcome()).isEqualTo("400 PASSWORD_INVALID");
        }
        assertThat(completeSignup(challenge, invitation).status()).isEqualTo(201);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "plain", "a@b", "a b@fitcore.test", "a@fitcore.test\nBcc: x@fitcore.test",
        "a@fitcore.test,b@fitcore.test", "\u212Aim@fitcore.test", "이름@fitcore.test", "a..b@fitcore.test"})
    void somethingThatIsNotOneAddressIsRefusedEverywhere(String email) throws Exception {
        for (String path : List.of(SIGNUP, FORGOT)) {
            assertThat(call(path, Map.of("email", email)).outcome()).isEqualTo("400 EMAIL_INVALID");
        }
        assertThat(login(email, PASSWORD).outcome()).isEqualTo("400 EMAIL_INVALID");
        assertThat(call(LINK, Map.of("email", email), socialAccount("kakao", 0).token()).outcome())
            .isEqualTo("400 EMAIL_INVALID");
    }

    // ---------------------------------------------------------------- 로그인

    @Test
    void failedLoginsLookTheSame() throws Exception {
        String email = newEmail();
        Account account = emailAccount(email, 0);
        String social = newEmail();
        socialAccount("kakao", newSubject(), social, 0);

        String wrong = login(email, NEW_PASSWORD).raw().getContentAsString();
        List<String> failures = new ArrayList<>(List.of(wrong,
            login(newEmail(), PASSWORD).raw().getContentAsString(), login(social, PASSWORD).raw().getContentAsString(),
            login(email, "").raw().getContentAsString(),
            call("/login", Map.of("email", email)).raw().getContentAsString()));
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", account.userId());
        failures.add(login(email, PASSWORD).raw().getContentAsString());

        assertThat(json.readTree(wrong).path("status").asInt()).isEqualTo(401);
        assertThat(failures.stream().map(EmailAuthFlowTest::withoutTime).distinct())
            .singleElement().asString().contains("EMAIL_LOGIN_FAILED");
    }

    @Test
    void repeatedLoginsAreLimitedForKnownAndUnknownAddressesAlike() throws Exception {
        String email = newEmail();
        emailAccount(email, 0);
        String owner = client;
        client = UUID.randomUUID().toString();
        for (String target : List.of(email, newEmail())) {
            for (int i = 0; i < 10; i++) {
                assertThat(login(target, "wrong password").outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
            }
            Reply limited = login(target, PASSWORD);
            assertThat(limited.outcome()).isEqualTo("429 RATE_LIMITED");
            assertThat(Integer.parseInt(limited.raw().getHeader("Retry-After"))).isBetween(1, 900);
        }
        client = owner; // 다른 곳에서 시도해도 본인은 들어온다.
        assertThat(login(email, PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void anotherMailWithinAMinuteIsRefusedForKnownAndUnknownAddressesAlike() throws Exception {
        String social = newEmail();
        socialAccount("kakao", newSubject(), social, 0);
        for (String email : List.of(social, newEmail())) {
            assertThat(call(SIGNUP, Map.of("email", email)).status()).isEqualTo(202);
            Reply limited = call(SIGNUP, Map.of("email", email.toUpperCase()));
            assertThat(limited.outcome()).isEqualTo("429 RATE_LIMITED");
            assertThat(Integer.parseInt(limited.raw().getHeader("Retry-After"))).isBetween(1, 60);
        }
    }

    @Test
    void withoutMailNothingThatNeedsAMailStarts() throws Exception {
        String email = newEmail();
        emailAccount(email, 0);
        int before = count("SELECT COUNT(*) FROM email_challenges");
        mailbox().configured = false;
        for (String address : List.of(email, newEmail())) {
            assertThat(call(SIGNUP, Map.of("email", address)).outcome()).isEqualTo("503 EMAIL_UNAVAILABLE");
            assertThat(call(FORGOT, Map.of("email", address)).outcome()).isEqualTo("503 EMAIL_UNAVAILABLE");
        }
        assertThat(call(LINK, Map.of("email", newEmail()), socialAccount("kakao", 0).token()).outcome())
            .isEqualTo("503 EMAIL_UNAVAILABLE");
        assertThat(count("SELECT COUNT(*) FROM email_challenges")).isEqualTo(before);
        assertThat(login(email, PASSWORD).status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- 재설정

    @Test
    void aResetEndsEverythingOpenedWithTheEmailLoginAndKeepsTheLinkedSocialLogin() throws Exception {
        String email = newEmail();
        Account account = emailAccount(email, 0);
        Session session = exchange(login(email, PASSWORD).text("loginCode"));
        String unexchanged = login(email, PASSWORD).text("loginCode");
        String socialLogin = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialLogin, account.userId(), newSubject());
        String social = tokenFor(account.userId(), socialLogin);
        String profile = profile(account.userId());

        Challenge challenge = challenge(FORGOT, email, null);
        assertThat(me(session.access()).status()).isEqualTo(200); // 요청만으로는 아무것도 바뀌지 않는다.
        assertThat(setPassword("/password/reset", challenge, "short", null).outcome()).isEqualTo("400 PASSWORD_INVALID");
        assertThat(setPassword("/password/reset", challenge, NEW_PASSWORD, null).outcome()).isEqualTo("204");

        assertThat(me(session.access()).status()).isEqualTo(401);
        assertThat(me(account.token()).status()).isEqualTo(401);
        assertThat(refresh(session)).startsWith("401");
        assertThat(exchangeReply(unexchanged).status()).isEqualTo(401);
        assertThat(me(social).status()).isEqualTo(200);
        assertThat(profile(account.userId())).isEqualTo(profile);
        assertThat(login(email, PASSWORD).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        assertThat(me(exchange(login(email, NEW_PASSWORD).text("loginCode")).access()).status()).isEqualTo(200);
        assertThat(nextMail(email).subject()).contains("비밀번호가 바뀌었습니다");
        assertThat(setPassword("/password/reset", challenge, PASSWORD, null).outcome()).isEqualTo("400 CODE_INVALID");
        assertThat(count("SELECT COUNT(*) FROM email_credentials WHERE social_account_id = ?",
            socialId("email", email))).isEqualTo(1);
    }

    /** 이메일 로그인이 없는 주소의 challengeId 로는, 코드를 알아맞히더라도 로그인이 생기지 않는다. */
    @Test
    void aResetNeverCreatesALogin() throws Exception {
        String email = newEmail();
        Account account = socialAccount("kakao", newSubject(), email, 0);
        EmailChallengeStore.Issued issued = challenges.issue(EmailChallengeStore.Purpose.RESET, email);

        assertThat(setPassword("/password/reset", new Challenge(issued.challengeId(), issued.code()), PASSWORD, null)
            .outcome()).isEqualTo("400 CODE_INVALID");
        assertThat(ownerOf("email", email)).isNull();
        assertThat(me(account.token()).status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- 연결

    @Test
    void aFreshSocialLoginAndAFreshMailboxProofAddTheEmailLogin() throws Exception {
        Account me = socialAccount("kakao", 10);
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date)"
            + " VALUES (RANDOM_UUID(), ?, CURRENT_DATE)", me.userId());
        String email = newEmail();
        String profile = profile(me.userId());
        assertThat(send(get(API + "/link"), me.token()).body().path("email").isNull()).isTrue();

        Challenge challenge = challenge(LINK, email, me.token());
        assertThat(ownerOf("email", email)).isNull();
        assertThat(setPassword("/link/confirm", new Challenge(challenge.id(), "22222222"), PASSWORD, me.token())
            .outcome()).isEqualTo("400 CODE_INVALID");
        assertThat(setPassword("/link/confirm", challenge, "short", me.token()).outcome())
            .isEqualTo("400 PASSWORD_INVALID");
        assertThat(setPassword("/link/confirm", challenge, PASSWORD, me.token()).outcome()).isEqualTo("204");

        assertThat(ownerOf("email", email)).isEqualTo(me.userId());
        assertThat(profile(me.userId())).isEqualTo(profile);
        Reply after = me(me.token()); // 지금 로그인은 그대로 쓴다.
        assertThat(after.status()).isEqualTo(200);
        assertThat(after.body().path("linkedProviders")).extracting(node -> node.asText())
            .containsExactlyInAnyOrder("email", "kakao");
        assertThat(send(get(API + "/link"), me.token()).text("email")).isEqualTo(email);
        Reply byEmail = me(exchange(login(email, PASSWORD).text("loginCode")).access());
        assertThat(byEmail.body()).isEqualTo(after.body());

        assertThat(call(LINK, Map.of("email", newEmail()), me.token()).outcome()).isEqualTo("409 INVALID_STATE");
    }

    @Test
    void linkingNeedsAFreshLoginAndTheLoginThatStartedIt() throws Exception {
        Account me = socialAccount("kakao", 0);
        Account other = socialAccount("google", 0);
        String email = newEmail();
        Challenge challenge = challenge(LINK, email, me.token());
        PrincipalDetails old = new PrincipalDetails(users.findById(me.userId()).orElseThrow(), Map.of(), me.socialId()) {
            @Override
            public boolean hasFreshLogin() {
                return false;
            }
        };
        var stale = authentication(new UsernamePasswordAuthenticationToken(old, null, old.getAuthorities()));

        assertThat(send(json(LINK, Map.of("email", newEmail())).with(stale), null).outcome())
            .isEqualTo("403 REAUTH_REQUIRED");
        assertThat(send(json("/link/confirm", Map.of("challengeId", challenge.id(), "code", challenge.code(),
            "password", PASSWORD)).with(stale), null).outcome()).isEqualTo("403 REAUTH_REQUIRED");
        assertThat(send(delete(API + "/link").with(stale), null).outcome()).isEqualTo("403 REAUTH_REQUIRED");
        // 남의 연결을 자기 로그인으로 끝낼 수 없다. 그래도 원래 사람의 코드는 남는다.
        assertThat(setPassword("/link/confirm", challenge, PASSWORD, other.token()).outcome())
            .isEqualTo("400 CODE_INVALID");
        assertThat(completeSignup(challenge, newInvitation()).outcome()).isEqualTo("400 CODE_INVALID");
        assertThat(ownerOf("email", email)).isNull();

        assertThat(setPassword("/link/confirm", challenge, PASSWORD, me.token()).outcome()).isEqualTo("204");
        assertThat(ownerOf("email", email)).isEqualTo(me.userId());
    }

    @Test
    void anAccountChangedAfterTheStartIsNotLinked() throws Exception {
        Account me = socialAccount("kakao", 0);
        String email = newEmail();
        Challenge challenge = challenge(LINK, email, me.token());
        jdbc.update("UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?", me.userId());

        assertThat(setPassword("/link/confirm", challenge, PASSWORD, tokenFor(me.userId(), me.socialId())).outcome())
            .isEqualTo("409 INVALID_STATE");
        assertThat(ownerOf("email", email)).isNull();
    }

    @Test
    void theLoginOfANewerEmptyEmailAccountMovesAndNoRecordDoes() throws Exception {
        Account me = socialAccount("kakao", 10);
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date)"
            + " VALUES (RANDOM_UUID(), ?, CURRENT_DATE)", me.userId());
        String email = newEmail();
        Account newer = emailAccount(email, 1);
        String mine = profile(me.userId());
        String theirs = profile(newer.userId());

        assertThat(setPassword("/link/confirm", challenge(LINK, email, me.token()), NEW_PASSWORD, me.token()).outcome())
            .isEqualTo("204");

        assertThat(ownerOf("email", email)).isEqualTo(me.userId());
        assertThat(profile(me.userId())).isEqualTo(mine);
        assertThat(profile(newer.userId())).isEqualTo(theirs); // 예전 계정의 행은 지우거나 합치지 않는다.
        assertThat(count("SELECT COUNT(*) FROM workout_sessions WHERE user_id = ?", me.userId())).isEqualTo(1);
        assertThat(me(newer.token()).status()).isEqualTo(401);
        assertThat(login(email, PASSWORD).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        Reply signedIn = me(exchange(login(email, NEW_PASSWORD).text("loginCode")).access());
        assertThat(signedIn.body()).isEqualTo(me(me.token()).body());
    }

    /** 기록이 있는 계정의 로그인은 떼어 내지 않는다. 옮길 수 있는 방향이 있을 때만 그쪽을 알려 준다. */
    @ParameterizedTest
    @CsvSource({"false, 409 REVERSE_REQUIRED", "true, 409 LINK_CONFLICT"})
    void anEmailAccountWithRecordsKeepsItsLogin(boolean bothHaveRecords, String outcome) throws Exception {
        Account me = socialAccount("kakao", 10);
        String email = newEmail();
        Account recorded = emailAccount(email, 1);
        for (Account account : bothHaveRecords ? List.of(me, recorded) : List.of(recorded)) {
            jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date)"
                + " VALUES (RANDOM_UUID(), ?, CURRENT_DATE)", account.userId());
        }

        Challenge challenge = challenge(LINK, email, me.token());
        assertThat(setPassword("/link/confirm", challenge, NEW_PASSWORD, me.token()).outcome()).isEqualTo(outcome);

        assertThat(ownerOf("email", email)).isEqualTo(recorded.userId());
        assertThat(me(recorded.token()).status()).isEqualTo(200); // 비밀번호와 세션도 그대로다.
        assertThat(login(email, PASSWORD).status()).isEqualTo(200);
        assertThat(login(email, NEW_PASSWORD).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        assertThat(me(me.token()).status()).isEqualTo(200);
    }

    @Test
    void theEmailLoginIsRemovedOnlyFromAnotherLoginAndTakesItsPasswordAlong() throws Exception {
        Account me = socialAccount("kakao", 0);
        String email = newEmail();
        assertThat(unlink(me.token()).outcome()).isEqualTo("409 INVALID_STATE");
        setPassword("/link/confirm", challenge(LINK, email, me.token()), PASSWORD, me.token());
        String byEmail = exchange(login(email, PASSWORD).text("loginCode")).access();
        String socialId = socialId("email", email);

        assertThat(unlink(byEmail).outcome()).isEqualTo("403 UNLINK_FORBIDDEN");
        assertThat(send(delete("/api/v1/auth/owner-link/email"), me.token()).outcome())
            .isEqualTo("403 ACCOUNT_ACCESS_DENIED");
        assertThat(unlink(me.token()).outcome()).isEqualTo("204");

        assertThat(ownerOf("email", email)).isNull();
        assertThat(count("SELECT COUNT(*) FROM email_credentials WHERE social_account_id = ?", socialId)).isZero();
        assertThat(me(byEmail).status()).isEqualTo(401);
        assertThat(login(email, PASSWORD).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        assertThat(me(me.token()).status()).isEqualTo(200);
    }

    @Test
    void withdrawalDeletesTheLoginAndThePasswordAndANewSignupNeedsAnotherInvitation() throws Exception {
        String email = newEmail();
        Account account = emailAccount(email, 0);

        assertThat(send(delete("/api/profile/me"), account.token()).status()).isBetween(200, 204);

        assertThat(ownerOf("email", email)).isNull();
        assertThat(count("SELECT COUNT(*) FROM email_credentials WHERE social_account_id = ?", account.socialId()))
            .isZero();
        assertThat(login(email, PASSWORD).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        ReflectionClock.advance(limiter);
        Challenge again = challenge(SIGNUP, email, null);
        assertThat(completeSignup(again, "").outcome()).isEqualTo("403 INVITATION_REQUIRED");
        assertThat(completeSignup(again, newInvitation()).status()).isEqualTo(201);
        assertThat(ownerOf("email", email)).isNotEqualTo(account.userId());
    }

    // ---------------------------------------------------------------- 경로와 로그

    @Test
    void onlyTheActivationRoutesAreOpenWithoutALogin() throws Exception {
        for (String path : List.of(LINK, "/link/confirm", "/signup", "/other", "/signup/start/x")) {
            assertThat(call(path, Map.of()).status()).as(path).isEqualTo(401);
        }
        for (MockHttpServletRequestBuilder request : List.of(get(API + "/link"), delete(API + "/link"),
            get(API + "/login"), get(API + "/signup/start"))) {
            assertThat(send(request, null).status()).isEqualTo(401);
        }
        for (String path : List.of("/signup/start", "/signup/complete", "/login", "/password/forgot", "/password/reset")) {
            Reply malformed = send(post(API + path).contentType(MediaType.APPLICATION_JSON).content("{"), null);
            assertThat(malformed.outcome()).as(path).isEqualTo("400 C001");
        }
    }

    @Test
    void secretsAreNotLoggedEvenAtDebugLevel(CapturedOutput output) throws Exception {
        List<String> loggers = List.of("org.springframework.security", "org.springframework.web", "com.fitcore");
        String email = newEmail();
        String invitation = newInvitation();
        List<String> secrets = new ArrayList<>(List.of(PASSWORD, NEW_PASSWORD, invitation, email));
        loggers.forEach(name -> logging.setLogLevel(name, LogLevel.DEBUG));
        try {
            Challenge signup = challenge(SIGNUP, email, null);
            completeSignup(signup, "refused-" + invitation);
            String signedUp = completeSignup(signup, invitation).text("loginCode");
            String signedIn = login(email, PASSWORD).text("loginCode");
            login(email, NEW_PASSWORD);
            Challenge reset = challenge(FORGOT, email, null);
            assertThat(setPassword("/password/reset", reset, NEW_PASSWORD, null).status()).isEqualTo(204);
            secrets.addAll(List.of(signup.code(), reset.code(), signedUp, signedIn));
            secrets.addAll(List.of(dashed(signup.code()), dashed(reset.code())));
        } finally {
            loggers.forEach(name -> logging.setLogLevel(name, null));
        }
        assertThat(output.getAll()).contains("Securing POST " + API + "/login"); // DEBUG 로그가 실제로 켜졌다.
        assertThat(secrets).hasSize(10).noneMatch(output.getAll()::contains);
    }

    // ---------------------------------------------------------------- helpers

    private MockHttpServletRequestBuilder json(String path, Map<String, ?> body) throws Exception {
        return post(API + path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    private static String dashed(String code) {
        return code.substring(0, 4) + "-" + code.substring(4);
    }

    /** 권한 epoch 는 로그인을 끝낼 때 바뀌므로 뺀 나머지. */
    private String profile(String userId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM user_profiles WHERE user_id = ?", userId);
        row.keySet().removeIf(column -> column.toLowerCase().endsWith("epoch") || column.equalsIgnoreCase("updated_at"));
        return row.toString();
    }

    private static String withoutTime(String body) {
        return body.replaceAll("\"timestamp\":(\"[^\"]*\"|\\[[^]]*])", "");
    }

    private static List<Integer> inParallel(Callable<Integer> one, Callable<Integer> two) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> action : List.of(one, two)) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            return List.of(futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS));
        }
    }
}
