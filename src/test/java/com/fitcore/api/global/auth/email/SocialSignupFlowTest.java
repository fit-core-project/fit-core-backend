package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.client.RestOperations;
import org.springframework.web.util.UriComponentsBuilder;

import com.fitcore.api.infrastructure.oauth.service.CustomOAuth2UserService;

/** 소셜 로그인의 인증 요청부터 돌아오는 주소까지 실제 필터로 확인한다. 소셜 제공자로 나가는 두 호출만 대신한다. */
@TestPropertySource(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + SocialSignupFlowTest.OWNER})
class SocialSignupFlowTest extends EmailAuthTestSupport {
    static final String OWNER = "Synthetic-Owner-Subject";
    private static final String BACK = FRONTEND + "/oauth2/redirect";
    private static final String SIGNED_IN = "\\Q" + BACK + "\\E#code=[A-Za-z0-9_-]{43}";
    private static final String OWNER_LINK = "/api/v1/auth/owner-link";

    @Autowired
    private CustomOAuth2UserService userService;
    @Autowired
    private SocialSignups signups;
    @Autowired
    private EmailAuthLimiter limiter;

    /** 다음 로그인에서 소셜 제공자가 알려 줄 사람. */
    private String subject;
    private String email;

    @TestConfiguration
    static class Provider {
        @Bean
        OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenClient() {
            return grant -> OAuth2AccessTokenResponse.withToken("synthetic")
                .tokenType(OAuth2AccessToken.TokenType.BEARER).expiresIn(60).build();
        }
    }

    @BeforeEach
    void someoneNewSignsIn() {
        subject = newSubject();
        email = newEmail();
        RestOperations provider = mock(RestOperations.class);
        when(provider.exchange(any(RequestEntity.class), any(ParameterizedTypeReference.class))).thenAnswer(call -> {
            Map<String, Object> person = Map.of("id", subject, "sub", subject, "email", email, "name", "synthetic");
            return ResponseEntity.ok(Map.of("id", subject, "sub", subject, "email", email, "name", "synthetic",
                "properties", Map.of("nickname", "synthetic"), "kakao_account", Map.of("email", email),
                "response", person));
        });
        AopTestUtils.<CustomOAuth2UserService>getUltimateTargetObject(userService).setRestOperations(provider);
    }

    @AfterEach
    void restoreClock() {
        ReflectionClock.restore(signups);
        ReflectionClock.restore(limiter);
    }

    // ---------------------------------------------------------------- 초대 없는 로그인

    @ParameterizedTest
    @ValueSource(strings = {"google", "kakao", "naver"})
    void aNewPersonWithoutAnInvitationGetsNoAccount(String provider) throws Exception {
        assertThat(signIn(provider, new MockHttpSession())).isEqualTo(BACK + "?error=INVITATION_REQUIRED");
        assertNoAccount(provider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"google", "kakao", "naver"})
    void anExistingPersonSignsInAsBefore(String provider) throws Exception {
        Account existing = socialAccount(provider, subject, email, 100);

        String back = signIn(provider, new MockHttpSession());

        assertThat(back).matches(SIGNED_IN);
        assertThat(me(sessionOf(back)).status()).isEqualTo(200);
        assertThat(ownerOf(provider, subject)).isEqualTo(existing.userId());
        assertThat(accountsWith(email)).isEqualTo(1);
    }

    /** 데이터를 초기화한 뒤에는 소유자를 초대할 사람이 없다. 설정된 식별자 하나에만 적용된다. */
    @Test
    void onlyTheConfiguredOwnerSignsUpWithoutAnInvitationAndNoOtherAccountCanTakeItsEmailLogin() throws Exception {
        subject = OWNER;
        String back = signIn("kakao", new MockHttpSession());
        assertThat(back).matches(SIGNED_IN);
        String ownerId = ownerOf("kakao", OWNER);
        String owner = sessionOf(back);
        assertThat(role(ownerId)).isEqualTo("ADMIN");

        String address = newEmail();
        assertThat(setPassword("/link/confirm", challenge(LINK, address, owner), PASSWORD, owner).outcome())
            .isEqualTo("204");
        assertThat(role(ownerId)).isEqualTo("ADMIN");
        Account other = socialAccount("google", 0);
        client = UUID.randomUUID().toString();
        ReflectionClock.advance(limiter);
        assertThat(setPassword("/link/confirm", challenge(LINK, address, other.token()), NEW_PASSWORD, other.token())
            .outcome()).isEqualTo("409 REVERSE_REQUIRED");
        assertThat(ownerOf("email", address)).isEqualTo(ownerId);
        assertThat(role(other.userId())).isEqualTo("MEMBER");
        // 소유자의 카카오 로그인은 이메일로 들어와서도 뗄 수 없다.
        String byEmail = exchange(login(address, PASSWORD).text("loginCode")).access();
        assertThat(send(delete(OWNER_LINK + "/kakao"), byEmail).outcome()).isEqualTo("403 UNLINK_FORBIDDEN");

        subject = OWNER.toLowerCase();
        email = newEmail();
        assertThat(signIn("kakao", new MockHttpSession())).isEqualTo(BACK + "?error=INVITATION_REQUIRED");
        subject = OWNER;
        assertThat(signIn("google", new MockHttpSession())).isEqualTo(BACK + "?error=INVITATION_REQUIRED");
    }

    // ---------------------------------------------------------------- 초대로 시작한 가입

    @ParameterizedTest
    @ValueSource(strings = {"google", "kakao", "naver"})
    void anInvitedPersonGetsOneAccountAndTheInvitationStaysOnTheServer(String provider) throws Exception {
        String invitation = newInvitation();
        String ticket = ticket(provider, invitation);
        MockHttpSession session = new MockHttpSession();

        MockHttpServletResponse opened = open(ticket, session);
        assertThat(opened.getStatus()).isEqualTo(303);
        assertThat(opened.getHeader("Location")).isEqualTo("/oauth2/authorization/" + provider);
        assertThat(opened.getHeader("Cache-Control")).contains("no-store");
        for (String name : Collections.list(session.getAttributeNames())) {
            assertThat(String.valueOf(session.getAttribute(name))).doesNotContain(invitation, ticket);
        }
        String authorization = authorize(provider, session);
        assertThat(authorization).doesNotContain(invitation, ticket);
        assertThat(claimedBy(invitation)).isNull(); // 소셜 확인이 끝나기 전에는 쓰지 않는다.
        String back = callback(provider, authorization, session);

        assertThat(back).matches(SIGNED_IN);
        assertThat(claimedBy(invitation)).isNotNull().isEqualTo(ownerOf(provider, subject));
        assertThat(accountsWith(email)).isEqualTo(1);
        assertThat(me(sessionOf(back)).status()).isEqualTo(200);
        assertThat(signIn(provider, new MockHttpSession())).matches(SIGNED_IN); // 다음부터는 초대가 필요 없다.
        assertThat(open(ticket, new MockHttpSession()).getStatus()).isEqualTo(403);
    }

    @Test
    void anExistingPersonDoesNotUseUpTheInvitation() throws Exception {
        Account existing = socialAccount("kakao", subject, email, 0);
        String invitation = newInvitation();

        assertThat(signUp("kakao", invitation)).matches(SIGNED_IN);

        assertThat(claimedBy(invitation)).isNull();
        assertThat(ownerOf("kakao", subject)).isEqualTo(existing.userId());
    }

    @Test
    void aRefusedInvitationLeavesNoAccount() throws Exception {
        String invitation = newInvitation();
        assertThat(signUp("kakao", "unknown")).isEqualTo(BACK + "?error=INVITATION_INVALID");
        assertNoAccount("kakao");

        invitations().failure = new DataAccessResourceFailureException("synthetic");
        assertThat(signUp("kakao", invitation)).isEqualTo(BACK + "?error=INVITATION_UNAVAILABLE");
        invitations().failure = new CannotAcquireLockException("synthetic");
        assertThat(signUp("kakao", invitation)).isEqualTo(BACK + "?error=SOCIAL_SIGNUP_FAILED");
        assertNoAccount("kakao");
        assertThat(claimedBy(invitation)).isNull();

        invitations().failure = null;
        assertThat(signUp("kakao", invitation)).matches(SIGNED_IN);
        assertThat(claimedBy(invitation)).isEqualTo(ownerOf("kakao", subject));
    }

    /** 소유자가 보낸 운영자·연구자 초대(V41)의 토큰. 제공자가 지정한 주소를 그대로 알려 줘도 메일함을 확인한 것은 아니다. */
    @ParameterizedTest
    @ValueSource(strings = {"google", "kakao", "naver"})
    void aStaffTokenNeverSignsUpASocialLoginAndStaysUnused(String provider) throws Exception {
        subject = OWNER;
        String owner = sessionOf(signIn("kakao", new MockHttpSession()));
        subject = newSubject();
        email = newEmail();
        String token = send(post("/api/v1/admin/delegation/invites").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("email", email, "grantType", "OPERATOR"))), owner).text("inviteToken");

        assertThat(signUp(provider, token)).isEqualTo(BACK + "?error=INVITATION_INVALID");

        assertNoAccount(provider);
        assertThat(accountsWith(email)).isZero();
        assertThat(completeSignup(challenge(SIGNUP, email, null), token).status()).isEqualTo(201);
    }

    @Test
    void theInvitationWorksOnlyForTheOneSignupThatOpenedIt() throws Exception {
        String invitation = newInvitation();
        // 열어 둔 채 그만두고 다시 누른 일반 로그인
        MockHttpSession abandoned = new MockHttpSession();
        open(ticket("kakao", invitation), abandoned);
        authorize("kakao", abandoned);
        assertThat(signIn("kakao", abandoned)).isEqualTo(BACK + "?error=INVITATION_REQUIRED");
        // 티켓을 받은 곳과 다른 제공자
        MockHttpSession switched = new MockHttpSession();
        open(ticket("kakao", invitation), switched);
        assertThat(signIn("google", switched)).isEqualTo(BACK + "?error=INVITATION_REQUIRED");
        // 소셜 화면에서 너무 오래 머문 경우
        MockHttpSession slow = new MockHttpSession();
        open(ticket("kakao", invitation), slow);
        String authorization = authorize("kakao", slow);
        ReflectionClock.advance(signups, Duration.ofMinutes(10));
        assertThat(callback("kakao", authorization, slow)).isEqualTo(BACK + "?error=INVITATION_REQUIRED");

        assertNoAccount("kakao");
        assertNoAccount("google");
        assertThat(claimedBy(invitation)).isNull();
    }

    @Test
    void cancellingAtTheProviderComesBackToTheFrontendOnlyForASignup() throws Exception {
        MockHttpSession session = new MockHttpSession();
        open(ticket("kakao", newInvitation()), session);
        assertThat(cancel("kakao", authorize("kakao", session), session)).isEqualTo(BACK + "?error=SOCIAL_SIGNUP_FAILED");

        MockHttpSession plain = new MockHttpSession();
        assertThat(cancel("kakao", authorize("kakao", plain), plain)).isEqualTo("/login?error");
    }

    /** 같은 이메일은 본인 확인 수단이 아니다. 초대가 있어도 기존 계정에 들어가거나 계정을 하나 더 만들지 않는다. */
    @Test
    void theEmailOfAnAccountMustBeLinkedExplicitly() throws Exception {
        String invitation = newInvitation();
        Account account = emailAccount(email, 0);
        assertThat(signUp("kakao", invitation)).isEqualTo(BACK + "?error=EXPLICIT_LINK_REQUIRED");
        assertThat(signIn("kakao", new MockHttpSession())).isEqualTo(BACK + "?error=EXPLICIT_LINK_REQUIRED");

        // 가입한 주소와 다른 주소를 이메일 로그인으로 연결한 계정
        Account social = socialAccount("google", 0);
        email = newEmail();
        setPassword("/link/confirm", challenge(LINK, email, social.token()), PASSWORD, social.token());
        email = email.toUpperCase();
        assertThat(signUp("kakao", invitation)).isEqualTo(BACK + "?error=EXPLICIT_LINK_REQUIRED");

        assertNoAccount("kakao");
        assertThat(claimedBy(invitation)).isNull();
        assertThat(me(account.token()).status()).isEqualTo(200);
    }

    @Test
    void ticketsAreCheckedBeforeAnythingIsStarted() throws Exception {
        assertThat(start("kakao", Map.of()).outcome()).isEqualTo("403 INVITATION_REQUIRED");
        assertThat(start("apple", Map.of("invitationCode", "any")).outcome()).isEqualTo("400 C001");

        String ticket = ticket("kakao", newInvitation());
        MockHttpSession session = new MockHttpSession();
        assertThat(open("0".repeat(64), session).getStatus()).isEqualTo(403);
        assertThat(open("bad", session).getStatus()).isEqualTo(403);
        Reply inTheAddress = send(post(API + "/social-signup/open?ticket=" + ticket).session(session)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED), null);
        assertThat(inTheAddress.outcome()).isEqualTo("403 TICKET_INVALID");
        assertThat(send(openRequest(ticket, session).header("Origin", "https://evil.example.test"), null).status())
            .isEqualTo(403);
        assertThat(session.getAttributeNames().hasMoreElements()).isFalse();

        assertThat(send(openRequest(ticket, session).header("Origin", FRONTEND), null).status()).isEqualTo(303);
        assertThat(open(ticket, new MockHttpSession()).getStatus()).isEqualTo(403);

        String late = ticket("kakao", newInvitation());
        ReflectionClock.advance(signups, Duration.ofMinutes(10));
        assertThat(open(late, new MockHttpSession()).getStatus()).isEqualTo(403);
    }

    // ---------------------------------------------------------------- 이메일 계정에 소셜 로그인 연결

    /** 소셜 계정이 비어 있으면 기존 연결 API 로 이메일 계정에 옮긴다. 이미 있는 사람이라 초대는 필요 없다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEmailAccountAddsASocialLoginThroughTheExistingLinkFlow(boolean alreadyRegistered) throws Exception {
        String address = newEmail();
        Account me = emailAccount(address, 10);
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date)"
            + " VALUES (RANDOM_UUID(), ?, CURRENT_DATE)", me.userId());
        Account old = alreadyRegistered ? socialAccount("google", subject, email, 20) : null;

        String ticket = send(post(OWNER_LINK + "/google/start"), me.token()).text("ticket");
        MockHttpSession session = new MockHttpSession();
        assertThat(send(post(OWNER_LINK + "/open").session(session)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("ticket", ticket), null).status()).isEqualTo(303);
        assertThat(signIn("google", session)).isEqualTo(FRONTEND + "/my?ownerLink=verified");
        assertThat(send(post(OWNER_LINK + "/google/confirm").contentType(MediaType.APPLICATION_JSON)
            .content("{\"ticket\":\"" + ticket + "\"}"), me.token()).outcome()).isEqualTo("204");

        assertThat(ownerOf("google", subject)).isEqualTo(me.userId());
        assertThat(count("SELECT COUNT(*) FROM workout_sessions WHERE user_id = ?", me.userId())).isEqualTo(1);
        String back = signIn("google", new MockHttpSession());
        assertThat(back).matches(SIGNED_IN);
        assertThat(me(sessionOf(back)).body()).isEqualTo(me(me.token()).body());
        Reply providers = send(get(OWNER_LINK + "/providers"), me.token());
        assertThat(providers.text("currentProvider")).isEqualTo("email");
        assertThat(providers.body().path("linkedProviders").toString()).isEqualTo("[\"google\"]");
        if (old != null) {
            assertThat(me(old.token()).status()).isEqualTo(401);
            assertThat(count("SELECT COUNT(*) FROM user_profiles WHERE user_id = ?", old.userId())).isEqualTo(1);
        }
    }

    // ---------------------------------------------------------------- helpers

    private void assertNoAccount(String provider) {
        assertThat(ownerOf(provider, subject)).isNull();
        assertThat(count("SELECT COUNT(*) FROM user_profiles WHERE LOWER(email) = LOWER(?) AND name = 'synthetic'"
            + " AND user_id NOT IN (SELECT user_id FROM social_accounts)", email)).isZero();
    }

    private String role(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private Reply start(String provider, Map<String, String> body) throws Exception {
        return call("/social-signup/" + provider + "/start", body);
    }

    private String ticket(String provider, String invitation) throws Exception {
        Reply started = start(provider, Map.of("invitationCode", invitation));
        assertThat(started.outcome()).isEqualTo("200");
        assertThat(started.text("ticket")).matches("[0-9a-f]{64}");
        return started.text("ticket");
    }

    private static MockHttpServletRequestBuilder openRequest(String ticket, MockHttpSession session) {
        return post(API + "/social-signup/open").session(session)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("ticket", ticket);
    }

    private MockHttpServletResponse open(String ticket, MockHttpSession session) throws Exception {
        return send(openRequest(ticket, session), null).raw();
    }

    /** 초대 코드 입력부터 프론트로 돌아오는 주소까지. */
    private String signUp(String provider, String invitation) throws Exception {
        MockHttpSession session = new MockHttpSession();
        assertThat(open(ticket(provider, invitation), session).getStatus()).isEqualTo(303);
        return signIn(provider, session);
    }

    private String signIn(String provider, MockHttpSession session) throws Exception {
        return callback(provider, authorize(provider, session), session);
    }

    /** 소셜 제공자로 보내는 주소. */
    private String authorize(String provider, MockHttpSession session) throws Exception {
        return send(get("/oauth2/authorization/" + provider).session(session), null).raw().getRedirectedUrl();
    }

    private String callback(String provider, String authorization, MockHttpSession session) throws Exception {
        return send(get("/login/oauth2/code/" + provider).session(session).param("state", state(authorization))
            .param("code", "synthetic-" + UUID.randomUUID()), null).raw().getRedirectedUrl();
    }

    private String cancel(String provider, String authorization, MockHttpSession session) throws Exception {
        return send(get("/login/oauth2/code/" + provider).session(session).param("state", state(authorization))
            .param("error", "access_denied"), null).raw().getRedirectedUrl();
    }

    private static String state(String authorization) {
        return UriComponentsBuilder.fromUriString(authorization).build(true).getQueryParams().getFirst("state")
            .replace("%3D", "=");
    }

    private String sessionOf(String back) throws Exception {
        List<String> parts = List.of(back.split("#code="));
        return exchange(parts.get(1)).access();
    }
}
