package com.fitcore.api.infrastructure.oauth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 카카오 계정 하나로 정해지는 단일 소유자와, 그 계정에 연결된 다른 소셜 로그인의 관리자 권한을 실제 필터로 확인한다.
 * 연결 절차 자체는 OwnerLink 쪽 책임이라 여기서는 연결이 끝난 DB 상태를 만든다. 모든 식별자는 합성 값이다.
 */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + MasterIdentitiesLoginTest.KAKAO,
    // 여러 명을 적던 예전 설정이 남아 있어도 아무 권한도 주지 않는다.
    "app.trainer.master.identities=google:" + MasterIdentitiesLoginTest.OLD_GOOGLE + ":" + MasterIdentitiesLoginTest.OLD_USER
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MasterIdentitiesLoginTest {
    static final String KAKAO = "Synthetic-Owner-Kakao-Anchor";
    static final String OLD_GOOGLE = "Synthetic-Old-Google";
    static final String OLD_USER = "00000000-0000-4000-8000-00000000000a";
    private static final String PROVIDERS = "/api/v1/auth/owner-link/providers";
    /** 관리자·개발용 경로 전체. 마지막 셋은 없어진 신청 심사와 매핑이 없는 경로라 소유자에게만 404 다. */
    private static final List<String> ADMIN_ROUTES = List.of("/api/admin/audit-logs", "/api/admin/ai-budget",
        "/api/admin/exercises", "/api/dev/logs",
        "/api/admin/trainer-applications", "/api/admin/unmapped", "/api/dev/unmapped");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private SocialAccountRepository socialAccountRepository;
    @Autowired
    private MasterBootstrapService masterBootstrapService;
    @Autowired
    private TrainerAccess trainerAccess;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetOwner() {
        jdbc.update("DELETE FROM social_accounts WHERE provider_id IN (?, ?)", KAKAO, OLD_GOOGLE);
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER'");
    }

    @Test
    void kakaoSignupOpensEveryAdminAndDevRouteWithoutTheLegacyRole() throws Exception {
        PrincipalDetails owner = login("kakao", KAKAO);
        String userId = owner.getUser().getUserId();

        assertThat(roleOf(userId)).isEqualTo("ADMIN");
        assertThat(statuses(tokenFor(owner))).containsExactly(200, 200, 200, 200, 404, 404, 404);
        assertOwnerFlag(tokenFor(owner), true);
        assertThat(jdbc.queryForObject("SELECT role FROM user_profiles WHERE user_id = ?", String.class, userId))
            .isEqualTo("ROLE_USER");

        // 다시 로그인해도 권한과 세션은 그대로다.
        long epoch = trainerAccess.epoch(userId);
        assertThat(login("kakao", KAKAO).getUser().getUserId()).isEqualTo(userId);
        assertThat(trainerAccess.epoch(userId)).isEqualTo(epoch);
        assertThat(isAdmin(tokenFor(owner))).isTrue();
    }

    @Test
    void nothingButTheExactKakaoLoginBecomesTheOwner() throws Exception {
        List<PrincipalDetails> outsiders = new ArrayList<>();
        outsiders.add(login("google", newSubject())); // 첫 가입자라는 이유로 관리자가 되지 않는다.
        outsiders.add(login("google", KAKAO));
        outsiders.add(login("naver", KAKAO));
        outsiders.add(login("kakao", KAKAO.toLowerCase()));
        outsiders.add(login("google", OLD_GOOGLE));

        for (PrincipalDetails outsider : outsiders) {
            String userId = outsider.getUser().getUserId();
            assertThat(roleOf(userId)).isEqualTo("MEMBER");
            assertDeniedButSignedIn(tokenFor(outsider));

            // 기존 role 과 account_role 을 모두 ADMIN 으로 바꿔도 소유자가 되지 않는다.
            jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN', account_role = 'ADMIN' WHERE user_id = ?", userId);
            assertDeniedButSignedIn(tokenFor(outsider));
            assertThat(userRepository.findById(userId).map(PrincipalDetails::new).orElseThrow().getAuthorities())
                .extracting("authority").containsExactly("ROLE_USER");
        }
    }

    @Test
    void linkedLoginsHaveTheSameAuthorityOnlyWhileTheyStayLinked() throws Exception {
        String owner = login("kakao", KAKAO).getUser().getUserId();
        String google = newSubject();
        String naver = newSubject();
        attach(owner, "google", google);
        attach(owner, "naver", naver);

        PrincipalDetails googleLogin = login("google", google);
        PrincipalDetails naverLogin = login("naver", naver);
        assertThat(List.of(googleLogin.getUser().getUserId(), naverLogin.getUser().getUserId()))
            .containsOnly(owner);
        String googleToken = tokenFor(googleLogin);
        String naverToken = tokenFor(naverLogin);
        for (String token : List.of(googleToken, naverToken)) {
            assertThat(statuses(token)).containsExactly(200, 200, 200, 200, 404, 404, 404);
            assertOwnerFlag(token, true);
        }

        // 연결이 끊기거나 다른 사용자에게 옮겨진 로그인은 토큰이 살아 있어도 관리자 권한뿐 아니라 로그인 자체가 끝난다.
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", google);
        jdbc.update("UPDATE social_accounts SET user_id = ? WHERE provider_id = ?", newUser(), naver);
        assertSignedOut(googleToken);
        assertSignedOut(naverToken);
        assertDeniedButSignedIn(tokenFor(login("naver", naver)));
        // 같은 식별자를 다시 연결해도 행이 다르면 예전 세션은 되살아나지 않는다.
        attach(owner, "google", google);
        assertSignedOut(googleToken);
    }

    @Test
    void missingOrForeignSocialAccountIdsAreRefused() throws Exception {
        PrincipalDetails owner = login("kakao", KAKAO);
        PrincipalDetails member = login("google", newSubject());
        UserProfileEntity ownerUser = userRepository.findById(owner.getUser().getUserId()).orElseThrow();

        // 소셜 계정 id 가 없던 예전 토큰은 일반 로그인으로만 남는다.
        assertDeniedButSignedIn(tokenFor(new PrincipalDetails(ownerUser, Map.of(), null)));
        for (String socialAccountId : List.of("", UUID.randomUUID().toString(), member.getSocialAccountId(),
            owner.getSocialAccountId().toUpperCase() + " ", KAKAO)) {
            assertSignedOut(tokenFor(new PrincipalDetails(ownerUser, Map.of(), socialAccountId)));
        }
        // 회원이 소유자의 소셜 계정 id 를 달아도 로그인되지 않는다.
        assertSignedOut(tokenFor(new PrincipalDetails(
            userRepository.findById(member.getUser().getUserId()).orElseThrow(), Map.of(), owner.getSocialAccountId())));
        assertThat(isAdmin(tokenFor(owner))).isTrue();
    }

    @Test
    void losingTheKakaoAnchorEndsAdminForEveryLinkedLogin() throws Exception {
        PrincipalDetails owner = login("kakao", KAKAO);
        String google = newSubject();
        attach(owner.getUser().getUserId(), "google", google);
        String kakaoToken = tokenFor(owner);
        String googleToken = tokenFor(login("google", google));
        assertThat(isAdmin(googleToken)).isTrue();

        jdbc.update("UPDATE social_accounts SET user_id = ? WHERE provider_id = ?", newUser(), KAKAO);
        assertDeniedButSignedIn(googleToken);
        assertSignedOut(kakaoToken); // 옮겨진 카카오 로그인으로는 이 계정에 더 들어올 수 없다.

        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", KAKAO);
        assertDeniedButSignedIn(googleToken);
    }

    /** 연결된 로그인은 이미 소유자인 계정의 권한을 함께 쓸 뿐, 스스로 소유자를 만들지 못한다. */
    @Test
    void aLinkedLoginNeverBootstrapsTheOwner() throws Exception {
        String user = newUser();
        String google = newSubject();
        attach(user, "kakao", KAKAO);
        attach(user, "google", google);

        String googleToken = tokenFor(login("google", google));
        assertThat(roleOf(user)).isEqualTo("MEMBER");
        assertDeniedButSignedIn(googleToken);

        login("kakao", KAKAO);
        assertThat(roleOf(user)).isEqualTo("ADMIN");
        assertThat(status("/api/admin/audit-logs", googleToken)).isEqualTo(401); // 승격 전 토큰은 끝난다.
        assertThat(isAdmin(tokenFor(login("google", google)))).isTrue();
    }

    @Test
    void demotedOrSuspendedOwnerLosesAccessAtOnce() throws Exception {
        PrincipalDetails owner = login("kakao", KAKAO);
        String userId = owner.getUser().getUserId();
        String token = tokenFor(owner);

        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", userId);
        assertDeniedButSignedIn(token);
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN', status = 'BANNED' WHERE user_id = ?", userId);
        assertThat(status("/api/admin/audit-logs", token)).isEqualTo(401);
        assertThatThrownBy(() -> login("kakao", KAKAO)).isInstanceOf(OAuth2AuthenticationException.class);

        jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', is_deleted = 1 WHERE user_id = ?", userId);
        assertThat(status("/api/admin/audit-logs", token)).isEqualTo(401);
    }

    /** 사용자 id 는 설정에 없으므로 데이터를 지운 뒤 다시 가입한 계정이 소유자가 된다. */
    @Test
    void afterADataResetTheSameKakaoLoginOwnsANewAccount() throws Exception {
        PrincipalDetails before = login("kakao", KAKAO);
        String oldToken = tokenFor(before);
        jdbc.update("DELETE FROM social_accounts WHERE user_id = ?", before.getUser().getUserId());
        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", before.getUser().getUserId());

        PrincipalDetails after = login("kakao", KAKAO);

        assertThat(after.getUser().getUserId()).isNotEqualTo(before.getUser().getUserId());
        assertThat(roleOf(after.getUser().getUserId())).isEqualTo("ADMIN");
        assertThat(isAdmin(tokenFor(after))).isTrue();
        assertThat(status("/api/admin/audit-logs", oldToken)).isEqualTo(401);
    }

    @Test
    void theOwnersEmailNeverAttachesAnotherLogin() {
        String user = newUser();
        attach(user, "kakao", KAKAO); // 아직 승격 전인 소유자
        String email = emailOf(user);
        assertThatThrownBy(() -> login("google", newSubject(), email)).isInstanceOf(OAuth2AuthenticationException.class);

        login("kakao", KAKAO);
        assertThatThrownBy(() -> login("naver", newSubject(), email)).isInstanceOf(OAuth2AuthenticationException.class);

        // 소유자의 카카오 로그인도 이메일이 같은 다른 계정에 붙지 않는다.
        String memberEmail = emailOf(newUser());
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", KAKAO);
        assertThatThrownBy(() -> login("kakao", KAKAO, memberEmail)).isInstanceOf(OAuth2AuthenticationException.class);
    }

    /** 이미 ADMIN 인 소유자의 로그인도 예전에 함께 있던 다른 관리자를 정리한다. */
    @Test
    void everyOwnerLoginLeavesExactlyOneAdmin() throws Exception {
        PrincipalDetails owner = login("kakao", KAKAO);
        PrincipalDetails old = login("google", OLD_GOOGLE);
        String oldId = old.getUser().getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", oldId);
        String oldToken = tokenFor(old);
        assertDeniedButSignedIn(oldToken);

        login("google", OLD_GOOGLE); // 소유자가 아닌 로그인은 아무것도 바꾸지 않는다.
        assertThat(roleOf(oldId)).isEqualTo("ADMIN");
        login("kakao", KAKAO);

        assertThat(jdbc.queryForList("SELECT user_id FROM user_profiles WHERE account_role = 'ADMIN'", String.class))
            .containsExactly(owner.getUser().getUserId());
        assertThat(status("/api/admin/audit-logs", oldToken)).isEqualTo(401);
        assertThat(isAdmin(tokenFor(owner))).isTrue();
    }

    @RepeatedTest(3)
    void parallelOwnerLoginsPromoteOnce() throws Exception {
        String owner = newUser();
        attach(owner, "kakao", KAKAO);
        String removed = newUser();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", removed);
        int parallel = 3;
        CyclicBarrier start = new CyclicBarrier(parallel);
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        try {
            List<Future<PrincipalDetails>> results = new ArrayList<>();
            for (int i = 0; i < parallel; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return login("kakao", KAKAO);
                }));
            }
            for (Future<PrincipalDetails> result : results) {
                assertThat(isAdmin(tokenFor(result.get(30, TimeUnit.SECONDS)))).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(trainerAccess.epoch(owner)).isEqualTo(1);
        assertThat(roleOf(removed)).isEqualTo("MEMBER");
        assertThat(trainerAccess.epoch(removed)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- helpers

    private void attach(String userId, String provider, String subject) {
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            UUID.randomUUID().toString(), userId, provider, subject);
    }

    private String newUser() {
        return userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(newEmail()).name("synthetic").status(UserStatus.ACTIVE).build()).getUserId();
    }

    private PrincipalDetails login(String provider, String subject) {
        return login(provider, subject, newEmail());
    }

    private PrincipalDetails login(String provider, String subject, String email) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(new MockHttpSession());
        CustomOAuth2UserService service = new CustomOAuth2UserService(
            request, userRepository, socialAccountRepository, masterBootstrapService) {
            @Override
            protected OAuth2User fetchOAuth2User(OAuth2UserRequest userRequest) {
                Map<String, Object> profile = Map.of("sub", subject, "id", subject, "email", email, "name", "synthetic");
                List<SimpleGrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
                return switch (provider) {
                    case "naver" -> new DefaultOAuth2User(authorities, Map.of("response", profile), "response");
                    case "kakao" -> new DefaultOAuth2User(authorities, Map.of("id", subject,
                        "kakao_account", Map.of("email", email), "properties", Map.of("nickname", "synthetic")), "id");
                    default -> new DefaultOAuth2User(authorities, profile, "sub");
                };
            }
        };
        InvitedLogin.prepare(service, provider, request.getSession());
        return (PrincipalDetails) new TransactionTemplate(transactionManager)
            .execute(status -> service.loadUser(userRequest(provider)));
    }

    private static OAuth2UserRequest userRequest(String provider) {
        ClientRegistration registration = ClientRegistration.withRegistrationId(provider)
            .clientId("synthetic-client")
            .clientSecret("synthetic-secret")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
            .authorizationUri("https://provider.invalid/authorize")
            .tokenUri("https://provider.invalid/token")
            .build();
        Instant now = Instant.now();
        return new OAuth2UserRequest(registration, new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.BEARER, "synthetic-token", now, now.plusSeconds(60)));
    }

    private String tokenFor(PrincipalDetails principal) {
        return tokenProvider.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }

    private boolean isAdmin(String token) throws Exception {
        return status("/api/admin/audit-logs", token) == 200;
    }

    /** 모든 관리자 경로는 403 이지만 일반 계정으로는 계속 쓸 수 있다. */
    private void assertDeniedButSignedIn(String token) throws Exception {
        assertThat(statuses(token)).containsOnly(403);
        assertThat(status("/api/profile/me", token)).isEqualTo(200);
        assertOwnerFlag(token, false);
    }

    /** 관리자 경로뿐 아니라 일반 경로에서도 로그인되지 않는다. */
    private void assertSignedOut(String token) throws Exception {
        assertThat(statuses(token)).containsOnly(401);
        assertThat(status("/api/profile/me", token)).isEqualTo(401);
        assertThat(status(PROVIDERS, token)).isEqualTo(401);
    }

    private void assertOwnerFlag(String token, boolean owner) throws Exception {
        mockMvc.perform(get(PROVIDERS).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andExpect(jsonPath("$.owner").value(owner));
    }

    private List<Integer> statuses(String token) throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (String route : ADMIN_ROUTES) {
            statuses.add(status(route, token));
        }
        return statuses;
    }

    private int status(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse().getStatus();
    }

    private String roleOf(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private String emailOf(String userId) {
        return jdbc.queryForObject("SELECT email FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private static String newEmail() {
        return UUID.randomUUID() + "@fitcore.test";
    }

    private static String newSubject() {
        return "s-" + UUID.randomUUID();
    }
}
