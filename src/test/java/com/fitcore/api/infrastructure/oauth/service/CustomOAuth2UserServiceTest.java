package com.fitcore.api.infrastructure.oauth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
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
import com.fitcore.api.infrastructure.oauth.OAuthLinkSession;

/** 외부 제공자 호출만 대체하고 로그인·연동·관리자 부트스트랩 규칙을 H2 로 확인한다. */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=google",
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
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'google' AND provider_id = ?", MASTER_SUBJECT);
    }

    @Test
    void firstMasterLoginReturnsAUsableAdminTokenAndLaterLoginsChangeNothing() {
        String email = newEmail();
        PrincipalDetails first = login("google", MASTER_SUBJECT, email, new MockHttpSession());
        String userId = first.getUser().getUserId();

        assertThat(roleOf(userId)).isEqualTo("ADMIN");
        assertThat(trainerAccess.activeAdmin(tokenProvider.getAuthentication(tokenFor(first)))).isTrue();

        long epoch = trainerAccess.epoch(userId);
        PrincipalDetails second = login("google", MASTER_SUBJECT, email, new MockHttpSession());
        assertThat(second.getUser().getUserId()).isEqualTo(userId);
        assertThat(trainerAccess.epoch(userId)).isEqualTo(epoch);
    }

    /** V14 이전부터 있던 소유자는 DB 수정 없이 설정과 재로그인만으로 관리자 API 를 되찾는다. */
    @Test
    void existingLegacyAdminReachesOwnerApisOnlyAfterTheMasterLogin() throws Exception {
        String owner = newExistingUser("ROLE_ADMIN");
        String identity = attachIdentity(owner, "google", MASTER_SUBJECT);
        String tokenBeforeLogin = tokenFor(
            new PrincipalDetails(userRepository.findById(owner).orElseThrow(), Map.of(), identity));
        assertOwnerApis(tokenBeforeLogin, 403);

        PrincipalDetails restored = login("google", MASTER_SUBJECT, newEmail(), new MockHttpSession());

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

    /** 두 역할은 서로 변환하지 않는다. 기존 role 로 보호되는 API 는 소유자 로그인만으로 열리지 않는다. */
    @Test
    void masterLoginDoesNotGrantTheLegacyAdminRole() throws Exception {
        String owner = newExistingUser("ROLE_USER");
        attachIdentity(owner, "google", MASTER_SUBJECT);

        String token = tokenFor(login("google", MASTER_SUBJECT, newEmail(), new MockHttpSession()));

        assertOwnerApis(token, 200);
        assertThat(statusOf(get("/api/admin/exercises"), token)).isEqualTo(403);
    }

    @Test
    void similarIdentitiesStayOrdinaryMembers() {
        PrincipalDetails otherProvider = login("naver", MASTER_SUBJECT, newEmail(), new MockHttpSession());
        PrincipalDetails otherSubject = login("google", MASTER_SUBJECT + "x", newEmail(), new MockHttpSession());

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

        assertThatThrownBy(() -> login("google", MASTER_SUBJECT, email, new MockHttpSession()))
            .isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(roleOf(existing)).isEqualTo("MEMBER");
        assertThat(identityCount(existing)).isEqualTo(1);
    }

    @Test
    void emailFallbackStaysForMembersButNotForTrainersOrPendingApplicants() {
        String memberEmail = newEmail();
        String member = login("naver", newSubject(), memberEmail, new MockHttpSession()).getUser().getUserId();
        assertThat(login("google", newSubject(), memberEmail, new MockHttpSession()).getUser().getUserId())
            .isEqualTo(member);

        String trainerEmail = newEmail();
        String trainer = login("naver", newSubject(), trainerEmail, new MockHttpSession()).getUser().getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?", trainer);
        assertThatThrownBy(() -> login("google", newSubject(), trainerEmail, new MockHttpSession()))
            .isInstanceOf(OAuth2AuthenticationException.class);

        String applicantEmail = newEmail();
        String applicant = login("naver", newSubject(), applicantEmail, new MockHttpSession()).getUser().getUserId();
        jdbc.update("INSERT INTO trainer_applications (user_id, status, display_name, notice_version, created_at)"
            + " VALUES (?, 'PENDING', 'synthetic', 't1', CURRENT_TIMESTAMP)", applicant);
        assertThatThrownBy(() -> login("google", newSubject(), applicantEmail, new MockHttpSession()))
            .isInstanceOf(OAuth2AuthenticationException.class);

        assertThat(identityCount(trainer)).isEqualTo(1);
        assertThat(identityCount(applicant)).isEqualTo(1);
    }

    @Test
    void linkStartedBeforeASuspensionCannotFinishAfterRestore() {
        String user = login("naver", newSubject(), newEmail(), new MockHttpSession()).getUser().getUserId();
        MockHttpSession session = new MockHttpSession();
        OAuthLinkSession.start(session, user, trainerAccess.epoch(user));
        // 정지 후 복구된 상태와 같다: ACTIVE 이지만 epoch 가 올랐다.
        jdbc.update("UPDATE user_profiles SET access_epoch = 2, min_token_epoch = 2 WHERE user_id = ?", user);

        assertThatThrownBy(() -> login("google", newSubject(), newEmail(), session))
            .isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(identityCount(user)).isEqualTo(1);
    }

    @Test
    void linkModeWorksOnceAndDoesNotCaptureTheNextLogin() {
        String owner = login("naver", newSubject(), newEmail(), new MockHttpSession()).getUser().getUserId();
        MockHttpSession session = new MockHttpSession();
        OAuthLinkSession.start(session, owner, trainerAccess.epoch(owner));

        assertThat(login("google", newSubject(), newEmail(), session).getUser().getUserId()).isEqualTo(owner);
        assertThat(login("google", newSubject(), newEmail(), session).getUser().getUserId()).isNotEqualTo(owner);

        // 끝내지 않고 오래 남은 연동 모드도 다음 로그인에 영향을 주지 않는다.
        OAuthLinkSession.start(session, owner, trainerAccess.epoch(owner));
        session.setAttribute("link_started_at", 0L);
        assertThat(login("google", newSubject(), newEmail(), session).getUser().getUserId()).isNotEqualTo(owner);
        assertThat(identityCount(owner)).isEqualTo(2);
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
        assertThat(statusOf(get("/api/admin/trainer-applications"), token)).isEqualTo(expected);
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
