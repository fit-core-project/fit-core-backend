package com.fitcore.api.infrastructure.oauth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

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
import com.fitcore.api.infrastructure.oauth.OAuthLinkSession;

/** identities 설정으로 기존 계정 두 개와 소셜 로그인 세 개를 함께 쓰는 소유자. 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.identities="
        + "google:" + MasterIdentitiesLoginTest.FIRST_GOOGLE + ":" + MasterIdentitiesLoginTest.FIRST
        + ",naver:" + MasterIdentitiesLoginTest.FIRST_NAVER + ":" + MasterIdentitiesLoginTest.FIRST
        + ",google:" + MasterIdentitiesLoginTest.SECOND_GOOGLE + ":" + MasterIdentitiesLoginTest.SECOND
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MasterIdentitiesLoginTest {
    static final String FIRST = "00000000-0000-4000-8000-00000000000a";
    static final String SECOND = "00000000-0000-4000-8000-00000000000b";
    static final String FIRST_GOOGLE = "Synthetic-First-Google";
    static final String FIRST_NAVER = "Synthetic-First-Naver";
    static final String SECOND_GOOGLE = "Synthetic-Second-Google";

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
    void resetOwners() {
        jdbc.update("DELETE FROM social_accounts WHERE provider_id IN (?, ?, ?) OR user_id IN (?, ?)",
            FIRST_GOOGLE, FIRST_NAVER, SECOND_GOOGLE, FIRST, SECOND);
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER'");
        for (String owner : List.of(FIRST, SECOND)) {
            int existing = jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', is_deleted = 0,"
                + " access_epoch = 0, min_token_epoch = 0 WHERE user_id = ?", owner);
            if (existing == 0) {
                jdbc.update("UPDATE user_profiles SET user_id = ? WHERE user_id = ?", owner, newUser());
            }
        }
    }

    @Test
    void twoExistingAccountsAreAdminsAtTheSameTimeWithoutMerging() throws Exception {
        attachAll();

        PrincipalDetails first = login("google", FIRST_GOOGLE);
        PrincipalDetails second = login("google", SECOND_GOOGLE);

        assertThat(first.getUser().getUserId()).isEqualTo(FIRST);
        assertThat(second.getUser().getUserId()).isEqualTo(SECOND);
        assertThat(roleOf(FIRST)).isEqualTo("ADMIN");
        assertThat(roleOf(SECOND)).isEqualTo("ADMIN");
        assertThat(adminStatus(tokenFor(first))).isEqualTo(200);
        assertThat(adminStatus(tokenFor(second))).isEqualTo(200);
        assertThat(identityCount(FIRST)).isEqualTo(2);
        assertThat(identityCount(SECOND)).isEqualTo(1);

        // 다시 로그인해도 서로의 역할과 세션을 건드리지 않는다.
        String firstToken = tokenFor(first);
        login("google", SECOND_GOOGLE);
        login("google", FIRST_GOOGLE);
        assertThat(trainerAccess.epoch(FIRST)).isEqualTo(1);
        assertThat(trainerAccess.epoch(SECOND)).isEqualTo(1);
        assertThat(adminStatus(firstToken)).isEqualTo(200);

        // 기존 role 은 따로 관리한다.
        assertThat(statusOf("/api/admin/exercises", firstToken)).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT role FROM user_profiles WHERE user_id = ?", String.class, FIRST))
            .isEqualTo("ROLE_USER");
    }

    @Test
    void bothListedLoginsOfOneAccountWork() throws Exception {
        attachAll();

        String google = tokenFor(login("google", FIRST_GOOGLE));
        PrincipalDetails naver = login("naver", FIRST_NAVER);

        assertThat(naver.getUser().getUserId()).isEqualTo(FIRST);
        assertThat(trainerAccess.epoch(FIRST)).isEqualTo(1);
        assertThat(adminStatus(google)).isEqualTo(200);
        assertThat(adminStatus(tokenFor(naver))).isEqualTo(200);
        assertThat(roleOf(SECOND)).isEqualTo("MEMBER");
    }

    @Test
    void unlistedLoginOfAListedAccountNeitherActivatesNorOpensAdmin() throws Exception {
        attachAll();
        String unlisted = newSubject();
        attach(FIRST, "naver", unlisted);

        assertThat(adminStatus(tokenFor(login("naver", unlisted)))).isEqualTo(403);
        assertThat(roleOf(FIRST)).isEqualTo("MEMBER");

        String listed = tokenFor(login("google", FIRST_GOOGLE));
        assertThat(adminStatus(tokenFor(login("naver", unlisted)))).isEqualTo(403);
        assertThat(adminStatus(listed)).isEqualTo(200);
    }

    @Test
    void listedIdentityOnAnotherUserGrantsNothing() throws Exception {
        String outsider = newUser();
        attach(outsider, "google", FIRST_GOOGLE);
        // 목록에 있는 두 사용자끼리도 식별자를 바꿔 쓸 수 없다.
        attach(FIRST, "google", SECOND_GOOGLE);

        for (PrincipalDetails login : List.of(login("google", FIRST_GOOGLE), login("google", SECOND_GOOGLE))) {
            String userId = login.getUser().getUserId();
            assertThat(roleOf(userId)).isEqualTo("MEMBER");
            assertThat(trainerAccess.epoch(userId)).isZero();
            // DB 의 역할이 ADMIN 이어도 사용자까지 맞아야 한다.
            jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", userId);
            assertThat(adminStatus(tokenFor(login))).isEqualTo(403);
        }
    }

    @Test
    void outsiderLoginStaysAnOrdinaryMember() throws Exception {
        PrincipalDetails outsider = login("google", newSubject());
        PrincipalDetails differentCase = login("google", FIRST_GOOGLE.toLowerCase());
        // 연결된 행이 없는 소유자 식별자는 별도의 일반 회원으로 가입될 뿐이다.
        PrincipalDetails unregistered = login("google", FIRST_GOOGLE);

        for (PrincipalDetails login : List.of(outsider, differentCase, unregistered)) {
            assertThat(login.getUser().getUserId()).isNotIn(FIRST, SECOND);
            assertThat(roleOf(login.getUser().getUserId())).isEqualTo("MEMBER");
            assertThat(adminStatus(tokenFor(login))).isEqualTo(403);
        }
    }

    @Test
    void nothingIsLinkedToOrFromAListedAccountAutomatically() {
        attach(SECOND, "google", SECOND_GOOGLE);
        String firstEmail = emailOf(FIRST);
        String memberEmail = emailOf(newUser());

        for (String subject : List.of(FIRST_GOOGLE, newSubject())) {
            assertThatThrownBy(() -> login("google", subject, firstEmail, new MockHttpSession()))
                .isInstanceOf(OAuth2AuthenticationException.class);
        }
        assertThatThrownBy(() -> login("google", FIRST_GOOGLE, memberEmail, new MockHttpSession()))
            .isInstanceOf(OAuth2AuthenticationException.class);

        MockHttpSession linking = new MockHttpSession();
        OAuthLinkSession.start(linking, FIRST, trainerAccess.epoch(FIRST));
        assertThatThrownBy(() -> login("google", FIRST_GOOGLE, firstEmail, linking))
            .isInstanceOf(OAuth2AuthenticationException.class);

        assertThat(identityCount(FIRST)).isZero();
        assertThat(roleOf(FIRST)).isEqualTo("MEMBER");
    }

    @Test
    void suspendedOrWithdrawnOwnerCannotActivateOrKeepAdmin() throws Exception {
        attachAll();
        String token = tokenFor(login("google", FIRST_GOOGLE));
        assertThat(adminStatus(token)).isEqualTo(200);

        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id IN (?, ?)", FIRST, SECOND);
        assertThat(adminStatus(token)).isEqualTo(401);
        assertThatThrownBy(() -> login("google", FIRST_GOOGLE)).isInstanceOf(OAuth2AuthenticationException.class);
        assertThatThrownBy(() -> login("google", SECOND_GOOGLE)).isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(roleOf(SECOND)).isEqualTo("MEMBER");

        jdbc.update("UPDATE user_profiles SET status = 'ACTIVE', is_deleted = 1 WHERE user_id = ?", FIRST);
        assertThat(adminStatus(token)).isEqualTo(401);
    }

    @Test
    void unlistedAdminLosesAccessAtOnceAndItsRoleAtTheNextOwnerLogin() throws Exception {
        attachAll();
        login("google", FIRST_GOOGLE);
        String second = tokenFor(login("google", SECOND_GOOGLE));
        String removed = newUser();
        String subject = newSubject();
        attach(removed, "google", subject);
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", removed);
        String removedToken = tokenFor(login("google", subject));

        assertThat(adminStatus(removedToken)).isEqualTo(403);
        assertThat(roleOf(removed)).isEqualTo("ADMIN");

        login("google", FIRST_GOOGLE); // 이미 ADMIN 인 소유자의 로그인도 목록에서 빠진 관리자를 정리한다.

        assertThat(roleOf(removed)).isEqualTo("MEMBER");
        assertThat(adminStatus(removedToken)).isEqualTo(401);
        assertThat(roleOf(SECOND)).isEqualTo("ADMIN");
        assertThat(adminStatus(second)).isEqualTo(200);
    }

    @Test
    void movedOrRemovedIdentityEndsTheAdminSession() throws Exception {
        attachAll();
        String token = tokenFor(login("google", FIRST_GOOGLE));
        String tokenBeforeActivation = tokenFor(new PrincipalDetails(
            userRepository.findById(SECOND).orElseThrow(), Map.of(), identityId(SECOND_GOOGLE)));
        login("google", SECOND_GOOGLE);
        assertThat(adminStatus(tokenBeforeActivation)).isEqualTo(401);

        jdbc.update("UPDATE social_accounts SET user_id = ? WHERE provider_id = ?", SECOND, FIRST_GOOGLE);
        assertThat(adminStatus(token)).isEqualTo(403);
        assertThat(adminStatus(tokenFor(login("google", FIRST_GOOGLE)))).isEqualTo(403);

        // 같은 식별자를 다시 연결해도 행이 다르면 예전 세션은 되살아나지 않는다.
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", FIRST_GOOGLE);
        assertThat(adminStatus(token)).isEqualTo(403);
        attach(FIRST, "google", FIRST_GOOGLE);
        assertThat(adminStatus(token)).isEqualTo(403);
    }

    @RepeatedTest(5)
    void parallelFirstLoginsNeverDemoteEachOther() throws Exception {
        attachAll();
        String removed = newUser();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", removed);
        List<List<String>> logins = List.of(
            List.of("google", FIRST_GOOGLE), List.of("naver", FIRST_NAVER), List.of("google", SECOND_GOOGLE));
        CyclicBarrier start = new CyclicBarrier(logins.size());
        ExecutorService pool = Executors.newFixedThreadPool(logins.size());
        try {
            List<Future<PrincipalDetails>> results = new ArrayList<>();
            for (List<String> identity : logins) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return login(identity.get(0), identity.get(1));
                }));
            }
            for (Future<PrincipalDetails> result : results) {
                assertThat(adminStatus(tokenFor(result.get(30, TimeUnit.SECONDS)))).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(roleOf(FIRST)).isEqualTo("ADMIN");
        assertThat(roleOf(SECOND)).isEqualTo("ADMIN");
        assertThat(trainerAccess.epoch(FIRST)).isEqualTo(1);
        assertThat(trainerAccess.epoch(SECOND)).isEqualTo(1);
        assertThat(roleOf(removed)).isEqualTo("MEMBER");
        assertThat(trainerAccess.epoch(removed)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- helpers

    private void attachAll() {
        attach(FIRST, "google", FIRST_GOOGLE);
        attach(FIRST, "naver", FIRST_NAVER);
        attach(SECOND, "google", SECOND_GOOGLE);
    }

    private void attach(String userId, String provider, String subject) {
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            UUID.randomUUID().toString(), userId, provider, subject);
    }

    private String newUser() {
        return userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(newEmail()).name("synthetic").status(UserStatus.ACTIVE).build()).getUserId();
    }

    private PrincipalDetails login(String provider, String subject) {
        return login(provider, subject, newEmail(), new MockHttpSession());
    }

    private PrincipalDetails login(String provider, String subject, String email, MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        CustomOAuth2UserService service = new CustomOAuth2UserService(
            request, userRepository, socialAccountRepository, masterBootstrapService) {
            @Override
            protected OAuth2User fetchOAuth2User(OAuth2UserRequest userRequest) {
                Map<String, Object> profile = Map.of("sub", subject, "id", subject, "email", email, "name", "synthetic");
                List<SimpleGrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
                return "naver".equals(provider)
                    ? new DefaultOAuth2User(authorities, Map.of("response", profile), "response")
                    : new DefaultOAuth2User(authorities, profile, "sub");
            }
        };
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

    private int adminStatus(String token) throws Exception {
        return statusOf("/api/admin/audit-logs", token);
    }

    private int statusOf(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse().getStatus();
    }

    private String roleOf(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private String emailOf(String userId) {
        return jdbc.queryForObject("SELECT email FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private String identityId(String subject) {
        return jdbc.queryForObject("SELECT id FROM social_accounts WHERE provider_id = ?", String.class, subject);
    }

    private int identityCount(String userId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM social_accounts WHERE user_id = ?", Integer.class, userId);
        return count == null ? 0 : count;
    }

    private static String newEmail() {
        return UUID.randomUUID() + "@fitcore.test";
    }

    private static String newSubject() {
        return "s-" + UUID.randomUUID();
    }
}
