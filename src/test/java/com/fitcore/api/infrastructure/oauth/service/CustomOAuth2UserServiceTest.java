package com.fitcore.api.infrastructure.oauth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.springframework.http.MediaType;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 외부 제공자 호출만 대체하고 로그인·연동·관리자 부트스트랩 규칙을 H2 로 확인한다. */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + CustomOAuth2UserServiceTest.MASTER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CustomOAuth2UserServiceTest {
    static final String MASTER_SUBJECT = "Synthetic-Master-OAuth-Test";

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
    void removeMasterIdentity() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
    }

    @Test
    void firstMasterLoginReturnsAUsableAdminTokenAndLaterLoginsChangeNothing() {
        String email = newEmail();
        PrincipalDetails first = login("kakao", MASTER_SUBJECT, email, new MockHttpSession());
        String userId = first.getUser().getUserId();

        assertThat(roleOf(userId)).isEqualTo("ADMIN");
        assertThat(trainerAccess.activeAdmin(tokenProvider.getAuthentication(tokenFor(first)))).isTrue();

        long epoch = trainerAccess.epoch(userId);
        PrincipalDetails second = login("kakao", MASTER_SUBJECT, email, new MockHttpSession());
        assertThat(second.getUser().getUserId()).isEqualTo(userId);
        assertThat(trainerAccess.epoch(userId)).isEqualTo(epoch);
    }

    /** V14 이전부터 있던 소유자는 DB 수정 없이 설정과 재로그인만으로 관리자 API 를 되찾는다. */
    @Test
    void existingLegacyAdminReachesOwnerApisOnlyAfterTheMasterLogin() throws Exception {
        String owner = newExistingUser("ROLE_ADMIN");
        String identity = attachIdentity(owner, "kakao", MASTER_SUBJECT);
        String tokenBeforeLogin = tokenFor(
            new PrincipalDetails(userRepository.findById(owner).orElseThrow(), Map.of(), identity));
        assertOwnerApis(tokenBeforeLogin, 403);

        PrincipalDetails restored = login("kakao", MASTER_SUBJECT, newEmail(), new MockHttpSession());

        assertThat(restored.getUser().getUserId()).isEqualTo(owner);
        assertThat(roleOf(owner)).isEqualTo("ADMIN");
        assertOwnerApis(tokenFor(restored), 200);
        assertThat(statusOf(get("/api/admin/exercises"), tokenFor(restored))).isEqualTo(200);
        // 승격 전에 발급된 토큰은 관리자 토큰이 되지 않고 끝난다.
        assertOwnerApis(tokenBeforeLogin, 401);
    }

    @Test
    void legacyAdminRoleWithoutTheMasterIdentityIsNeverPromotedByLogin() throws Exception {
        String legacyAdmin = newExistingUser("ROLE_ADMIN");
        String subject = newSubject();
        attachIdentity(legacyAdmin, "google", subject);

        PrincipalDetails principal = login("google", subject, newEmail(), new MockHttpSession());

        assertThat(principal.getUser().getUserId()).isEqualTo(legacyAdmin);
        assertThat(roleOf(legacyAdmin)).isEqualTo("MEMBER");
        assertThat(trainerAccess.epoch(legacyAdmin)).isZero();
        assertOwnerApis(tokenFor(principal), 403);
    }

    /** 두 역할은 서로 변환하지 않는다. 소유자는 기존 role 없이도 모든 관리자 API 를 쓴다. */
    @Test
    void masterLoginOpensEveryAdminApiWithoutChangingTheLegacyRole() throws Exception {
        String owner = newExistingUser("ROLE_USER");
        attachIdentity(owner, "kakao", MASTER_SUBJECT);

        String token = tokenFor(login("kakao", MASTER_SUBJECT, newEmail(), new MockHttpSession()));

        assertOwnerApis(token, 200);
        assertThat(statusOf(get("/api/admin/exercises"), token)).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT role FROM user_profiles WHERE user_id = ?", String.class, owner))
            .isEqualTo("ROLE_USER");
    }

    @Test
    void similarIdentitiesStayOrdinaryMembers() {
        PrincipalDetails otherProvider = login("naver", MASTER_SUBJECT, newEmail(), new MockHttpSession());
        PrincipalDetails otherSubject = login("kakao", MASTER_SUBJECT + "x", newEmail(), new MockHttpSession());

        for (PrincipalDetails principal : List.of(otherProvider, otherSubject)) {
            assertThat(roleOf(principal.getUser().getUserId())).isEqualTo("MEMBER");
            assertThat(trainerAccess.activeMember(principal.getUser().getUserId())).isTrue();
            assertThat(trainerAccess.activeAdmin(tokenProvider.getAuthentication(tokenFor(principal)))).isFalse();
        }
    }

    @Test
    void masterIdentityIsNeverAttachedByMatchingEmail() {
        String email = newEmail();
        String existing = login("naver", newSubject(), email, new MockHttpSession()).getUser().getUserId();

        assertThatThrownBy(() -> login("kakao", MASTER_SUBJECT, email, new MockHttpSession()))
            .isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(roleOf(existing)).isEqualTo("MEMBER");
        assertThat(identityCount(existing)).isEqualTo(1);
    }

    @Test
    void firstLoginOfEachProviderCreatesOneMemberAndLaterLoginsReuseIt() {
        for (String provider : List.of("google", "kakao", "naver")) {
            String subject = newSubject();
            long users = userRepository.count();
            String userId = login(provider, subject, newEmail(), new MockHttpSession()).getUser().getUserId();

            // 제공자에서 이메일이 바뀌어도 고유 ID가 같으면 같은 회원이다.
            assertThat(login(provider, subject, newEmail(), new MockHttpSession()).getUser().getUserId())
                .isEqualTo(userId);
            assertThat(userRepository.count()).isEqualTo(users + 1);
            assertThat(identityCount(userId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT CONCAT(role, account_role) FROM user_profiles WHERE user_id = ?",
                String.class, userId)).isEqualTo("ROLE_USERMEMBER");
        }
    }

    @Test
    void sameEmailNeverSignsInToOrLinksAnExistingAccount() {
        for (String role : List.of("MEMBER", "TRAINER", "ADMIN")) {
            String email = newEmail();
            String existing = login("naver", newSubject(), email, new MockHttpSession()).getUser().getUserId();
            jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, existing);
            long users = userRepository.count();

            for (String provider : List.of("google", "kakao", "naver")) {
                assertThatThrownBy(() -> login(provider, newSubject(), email, new MockHttpSession()))
                    .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                        e -> assertThat(e.getError().getErrorCode()).isEqualTo("explicit_link_required"));
            }
            assertThat(identityCount(existing)).isEqualTo(1);
            assertThat(userRepository.count()).isEqualTo(users);
        }
    }

    @Test
    void loginWithoutAProviderSubjectIsRefused() {
        long users = userRepository.count();
        for (String subject : List.of("null", "", " ")) {
            assertThatThrownBy(() -> login("kakao", subject, newEmail(), new MockHttpSession()))
                .isInstanceOf(OAuth2AuthenticationException.class);
        }
        assertThat(userRepository.count()).isEqualTo(users);
    }

    @RepeatedTest(3)
    void parallelFirstLoginsCreateOneMember() throws Exception {
        String subject = newSubject();
        String email = newEmail();
        long users = userRepository.count();
        CyclicBarrier start = new CyclicBarrier(3);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        return login("google", subject, email, new MockHttpSession()).getUser().getUserId();
                    } catch (OAuth2AuthenticationException e) {
                        return null; // 겹친 요청은 가입하지 못하고 로그인 실패로 끝난다.
                    }
                }));
            }
            Set<String> userIds = new HashSet<>();
            for (Future<String> result : results) {
                userIds.add(result.get(30, TimeUnit.SECONDS));
            }
            userIds.remove(null);
            assertThat(userIds).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(userRepository.count()).isEqualTo(users + 1);
    }

    /** 세션만으로 다음 로그인을 연결하던 방식은 없어졌고, 남아 있던 세션 값도 무시한다. */
    @Test
    void legacyLinkModeIsGoneAndLeftoverSessionValuesDoNothing() throws Exception {
        PrincipalDetails owner = login("naver", newSubject(), newEmail(), new MockHttpSession());
        String ownerId = owner.getUser().getUserId();
        MvcResult result = mockMvc.perform(post("/api/v1/auth/set-link-mode")
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + tokenFor(owner))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(410);
        assertThat(result.getRequest().getSession(false)).isNull();

        MockHttpSession session = new MockHttpSession();
        session.setAttribute("oauth_mode", "link");
        session.setAttribute("link_user_id", ownerId);
        session.setAttribute("link_epoch", trainerAccess.epoch(ownerId));
        session.setAttribute("link_started_at", System.currentTimeMillis());
        assertThat(login("google", newSubject(), newEmail(), session).getUser().getUserId()).isNotEqualTo(ownerId);
        assertThat(identityCount(ownerId)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- helpers

    /** V14 직후의 기존 계정: 기존 role 만 있고 account_role 은 기본값 MEMBER 다. */
    private String newExistingUser(String legacyRole) {
        String userId = userRepository.saveAndFlush(
            UserProfileEntity.builder().email(newEmail()).name("synthetic").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET role = ? WHERE user_id = ?", legacyRole, userId);
        assertThat(roleOf(userId)).isEqualTo("MEMBER");
        return userId;
    }

    private String attachIdentity(String userId, String provider, String subject) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, userId, provider, subject);
        return id;
    }

    private void assertOwnerApis(String token, int expected) throws Exception {
        assertThat(statusOf(get("/api/admin/audit-logs"), token)).isEqualTo(expected);
        assertThat(statusOf(get("/api/admin/ai-budget"), token)).isEqualTo(expected);
        // 신청 심사는 없어졌다. 소유자에게는 404 지만 다른 로그인은 여전히 경로 규칙에서 먼저 막힌다.
        assertThat(statusOf(get("/api/admin/trainer-applications"), token)).isEqualTo(expected == 200 ? 404 : expected);
        assertThat(statusOf(post("/api/admin/accounts/search").contentType(MediaType.APPLICATION_JSON)
            .content("{\"queryType\":\"NICKNAME_PREFIX\",\"query\":\"synthetic\"}"), token)).isEqualTo(expected);
    }

    private int statusOf(MockHttpServletRequestBuilder request, String token) throws Exception {
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse().getStatus();
    }

    private PrincipalDetails login(String provider, String subject, String email, MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        CustomOAuth2UserService service = new CustomOAuth2UserService(
            request, userRepository, socialAccountRepository, masterBootstrapService) {
            @Override
            protected OAuth2User fetchOAuth2User(OAuth2UserRequest userRequest) {
                Map<String, Object> profile = Map.of("sub", subject, "id", subject, "email", email, "name", "synthetic",
                    "kakao_account", Map.of("email", email));
                List<SimpleGrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
                return switch (provider) {
                    case "naver" -> new DefaultOAuth2User(authorities, Map.of("response", profile), "response");
                    case "kakao" -> new DefaultOAuth2User(authorities, Map.of("id", subject,
                        "kakao_account", Map.of("email", email), "properties", Map.of("nickname", "synthetic")), "id");
                    default -> new DefaultOAuth2User(authorities, profile, "sub");
                };
            }
        };
        InvitedLogin.prepare(service, provider, session);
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

    private String roleOf(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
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
