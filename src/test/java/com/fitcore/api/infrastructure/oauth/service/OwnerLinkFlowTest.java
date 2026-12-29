package com.fitcore.api.infrastructure.oauth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.OAuth2SuccessHandler;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;

/** 외부 제공자의 사용자 정보만 대체한다. 관리자 설정은 꺼져 있고 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = "app.trainer.owner-link.identities="
    + "kakao:" + OwnerLinkFlowTest.KAKAO + ":" + OwnerLinkFlowTest.OWNER
    + ",google:" + OwnerLinkFlowTest.GOOGLE + ":" + OwnerLinkFlowTest.OLD_GOOGLE
    + ",naver:" + OwnerLinkFlowTest.NAVER + ":" + OwnerLinkFlowTest.OLD_NAVER)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OwnerLinkFlowTest {
    static final String OWNER = "00000000-0000-4000-8000-0000000000c1";
    static final String OLD_GOOGLE = "00000000-0000-4000-8000-0000000000c2";
    static final String OLD_NAVER = "00000000-0000-4000-8000-0000000000c3";
    static final String KAKAO = "Synthetic-Owner-Kakao";
    static final String GOOGLE = "Synthetic-Owner-Google";
    static final String NAVER = "Synthetic-Owner-Naver";
    private static final String API = "/api/v1/auth/owner-link";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private SocialAccountRepository socialAccountRepository;
    @Autowired
    private MasterBootstrapService masterBootstrapService;
    @Autowired
    private OwnerLinkService ownerLinks;
    @Autowired
    private OAuth2SuccessHandler successHandler;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private ClientRegistrationRepository registrations;

    private String kakaoId;
    private String jwt;

    @BeforeEach
    void setUp() {
        for (String user : List.of(OWNER, OLD_GOOGLE, OLD_NAVER)) {
            jdbc.update("DELETE FROM workout_sessions WHERE user_id = ?", user);
            jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", user);
            jdbc.update("UPDATE user_profiles SET user_id = ? WHERE user_id = ?", user, newUser());
        }
        kakaoId = attach(OWNER, "kakao", KAKAO);
        attach(OLD_GOOGLE, "google", GOOGLE);
        attach(OLD_NAVER, "naver", NAVER);
        jwt = tokenFor(OWNER, kakaoId);
    }

    @AfterEach
    void restoreClock() {
        setClock(Clock.systemUTC());
    }

    @Test
    void movesBothLoginsWithTheSameKakaoSessionAndGrantsNothing() throws Exception {
        String oldToken = tokenFor(OLD_GOOGLE, socialId(GOOGLE));
        jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version)"
            + " VALUES (?, 'SERVICE', 1, 't')", OWNER);
        jdbc.update("UPDATE user_profiles SET access_epoch = 3 WHERE user_id = ?", OWNER);
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
            + " VALUES (?, ?, ?, 0, 3, CURRENT_TIMESTAMP)", UUID.randomUUID().toString(), newUser(), OWNER);
        assertThat(currentLinks(OWNER)).isEqualTo(1);
        Map<String, Object> oldProfile = profile(OLD_GOOGLE);
        assertThat(providers(jwt)).isEqualTo("{\"providers\":[\"google\",\"naver\"]}");

        String ticket = verifiedTicket("google", GOOGLE);
        assertThat(ownerOf(GOOGLE)).isEqualTo(OLD_GOOGLE); // 확인만으로는 옮기지 않는다.
        assertThat(confirm("google", ticket, jwt)).isEqualTo(204);

        assertThat(ownerOf(GOOGLE)).isEqualTo(OWNER);
        assertThat(epochs(OWNER)).containsExactly(3L, 0L);
        assertThat(currentLinks(OWNER)).isEqualTo(1);
        assertThat(epochs(OLD_GOOGLE)).containsExactly(1L, 1L);
        assertThat(profile(OLD_GOOGLE)).isEqualTo(oldProfile);
        assertThat(status(get("/api/v1/auth/owner-link/providers"), oldToken)).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT granted FROM trainer_privacy_consents WHERE user_id = ?",
            Integer.class, OWNER)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT CONCAT(role, account_role) FROM user_profiles WHERE user_id = ?",
            String.class, OWNER)).isEqualTo("ROLE_USERMEMBER");
        assertThat(confirm("google", ticket, jwt)).isEqualTo(403);
        assertThat(start("google", jwt).getStatus()).isEqualTo(409);

        assertThat(providers(jwt)).isEqualTo("{\"providers\":[\"naver\"]}");
        assertThat(confirm("naver", verifiedTicket("naver", NAVER), jwt)).isEqualTo(204);
        assertThat(ownerOf(NAVER)).isEqualTo(OWNER);
        assertThat(epochs(OWNER)).containsExactly(3L, 0L);
        assertThat(currentLinks(OWNER)).isEqualTo(1);
        assertThat(epochs(OLD_NAVER)).containsExactly(1L, 1L);
        assertThat(providers(jwt)).isEqualTo("{\"providers\":[]}");
    }

    @Test
    void onlyTheListedKakaoLoginCanAct() throws Exception {
        String outsider = newUser();
        String outsiderJwt = tokenFor(outsider, attach(outsider, "kakao", "s-" + UUID.randomUUID()));
        String otherLogin = tokenFor(OWNER, attach(OWNER, "kakao", "s-" + UUID.randomUUID()));
        String noLogin = tokenFor(OWNER, null);
        String verified = verifiedTicket("google", GOOGLE);

        for (String token : List.of(outsiderJwt, otherLogin, noLogin, tokenFor(OLD_GOOGLE, socialId(GOOGLE)))) {
            assertThat(providers(token)).isEqualTo("{\"providers\":[]}");
            assertThat(start("naver", token).getStatus()).isEqualTo(403);
            assertThat(confirm("google", verified, token)).isEqualTo(403);
        }
        assertThat(status(get(API + "/providers"), null)).isEqualTo(401);
        assertThat(status(post(API + "/google/start"), null)).isEqualTo(401);
        assertThat(confirm("google", verified, null)).isEqualTo(401);
        assertThat(start("kakao", jwt).getStatus()).isEqualTo(403);
        assertThat(ownerOf(GOOGLE)).isEqualTo(OLD_GOOGLE);
        assertThat(confirm("google", verified, jwt)).isEqualTo(204);
    }

    @Test
    void badOrUnverifiedOrReusedTicketsAreRefused() throws Exception {
        assertThat(open("0".repeat(64)).getStatus()).isEqualTo(403);
        assertThat(open("nope").getStatus()).isEqualTo(403);
        String ticket = ticket("google");
        assertThat(mockMvc.perform(post(API + "/open?ticket=" + ticket)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mockMvc.perform(post(API + "/open").contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .param("ticket", ticket).param("next", "x")).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mockMvc.perform(post(API + "/open").contentType(MediaType.APPLICATION_JSON)
            .content("{}")).andReturn().getResponse().getStatus()).isEqualTo(415);

        assertThat(open(ticket).getStatus()).isEqualTo(303);
        assertThat(open(ticket).getStatus()).isEqualTo(403);
        assertThat(confirm("google", ticket, jwt)).isEqualTo(403); // 확인 전. 이 시도로 티켓은 끝난다.
        assertThat(confirm("google", verifiedTicket("google", GOOGLE).replace('a', 'b') + "0", jwt)).isEqualTo(403);
        assertThat(confirm("naver", verifiedTicket("google", GOOGLE), jwt)).isEqualTo(403);
        assertThat(ownerOf(GOOGLE)).isEqualTo(OLD_GOOGLE);
    }

    @Test
    void expiredTicketsAreConflictsAndNeverBecomeANormalLogin() throws Exception {
        MockHttpSession session = new MockHttpSession();
        open(ticket("google"), session);
        String verified = verifiedTicket("naver", NAVER);
        String unopened = ticket("naver");
        setClock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(5)));

        assertThat(open(unopened).getStatus()).isEqualTo(409);
        assertThat(confirm("naver", unopened, jwt)).isEqualTo(409);
        assertThat(confirm("naver", verified, jwt)).isEqualTo(403); // 새 티켓이 앞의 티켓을 대신했다.
        assertThatThrownBy(() -> socialLogin("google", GOOGLE, session))
            .isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(epochs(OWNER)).containsExactly(0L, 0L);
    }

    @Test
    void aDifferentSocialAccountFailsTheProof() throws Exception {
        long users = userRepository.count();
        for (List<String> wrong : List.of(List.of("google", "s-other"), List.of("google", GOOGLE.toLowerCase()),
            List.of("naver", GOOGLE), List.of("naver", NAVER))) {
            String ticket = ticket("google");
            MockHttpSession session = new MockHttpSession();
            open(ticket, session);
            assertThatThrownBy(() -> socialLogin(wrong.get(0), wrong.get(1), session))
                .isInstanceOf(OAuth2AuthenticationException.class);
            assertThat(confirm("google", ticket, jwt)).isEqualTo(403);
        }
        assertThat(userRepository.count()).isEqualTo(users);
        assertThat(ownerOf(GOOGLE)).isEqualTo(OLD_GOOGLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE user_profiles SET nickname = 'x' WHERE user_id = ?",
        "UPDATE user_profiles SET body_weight_kg = 70 WHERE user_id = ?",
        "UPDATE user_profiles SET profile_version = 2 WHERE user_id = ?",
        "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
        "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?",
        "UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?",
        "UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?",
        "UPDATE social_accounts SET provider_id = 'moved' WHERE user_id = ?",
        "INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES ('extra', ?, 'kakao', 'extra')",
        "INSERT INTO workout_sessions (workout_session_id, user_id, workout_date) VALUES ('w', ?, CURRENT_DATE)",
        "INSERT INTO trainer_pt_participants (user_id) VALUES (?)"})
    void changedSourceIsNeverOfferedOrMoved(String change) throws Exception {
        String ticket = verifiedTicket("google", GOOGLE);
        jdbc.update(change, OLD_GOOGLE);

        assertThat(providers(jwt)).isEqualTo("{\"providers\":[\"naver\"]}");
        assertThat(start("google", jwt).getStatus()).isEqualTo(409);
        assertThat(confirm("google", ticket, jwt)).isEqualTo(409);
        assertThat(socialAccountRepository.findByUserUserId(OWNER)).hasSize(1);
        assertThat(epochs(OWNER)).containsExactly(0L, 0L);
    }

    @Test
    void ownerEpochChangeAndParallelConfirmsMoveAtMostOnce() throws Exception {
        String stale = verifiedTicket("google", GOOGLE);
        jdbc.update("UPDATE user_profiles SET access_epoch = 1 WHERE user_id = ?", OWNER);
        assertThat(confirm("google", stale, jwt)).isEqualTo(409);

        String ticket = verifiedTicket("google", GOOGLE);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                results.add(pool.submit(() -> confirm("google", ticket, jwt)));
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).containsExactlyInAnyOrder(204, 403, 403, 403);
        } finally {
            pool.shutdownNow();
        }
        assertThat(epochs(OWNER)).containsExactly(1L, 0L);
        assertThat(epochs(OLD_GOOGLE)).containsExactly(1L, 1L);
    }

    @Test
    void providerDenialReturnsToTheFrontendAndLeavesNormalLoginAlone() throws Exception {
        MockHttpSession session = new MockHttpSession();
        open(ticket("google"), session);
        // 위조된 콜백은 진행 중인 확인을 일반 로그인으로 바꾸지 못한다.
        assertThat(callback("google", "forged", session)).endsWith("/my?ownerLink=failed");
        assertThat(callback("google", authorize("google", session), session)).endsWith("/my?ownerLink=failed");

        // 그만둔 뒤 다시 누른 일반 로그인은 기본 동작 그대로다.
        assertThat(callback("google", authorize("google", session), session)).isEqualTo("/login?error");
        assertThat(mockMvc.perform(get("/login?error")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(socialLogin("google", GOOGLE, session)).isInstanceOf(PrincipalDetails.class);
    }

    /** 사용자 식별자를 담는 테이블이 새로 생기면 빈 계정 판단에 넣을지 정해야 한다. */
    @Test
    void everyTableWithAUserColumnIsCheckedOrKnowinglySkipped() throws Exception {
        Set<String> known = new TreeSet<>(Set.of("user_profiles.user_id", "social_accounts.user_id",
            "ai_request_limits.user_id", "account_audit_logs.actor_user_id", "account_audit_logs.target_user_id"));
        Class<?> store = Class.forName("com.fitcore.api.domain.trainer.account.OwnerLinkStore");
        @SuppressWarnings("unchecked")
        Map<String, List<String>> checked =
            (Map<String, List<String>>) ReflectionTestUtils.getField(store, "USER_RECORDS");
        checked.forEach((table, columns) -> columns.forEach(column -> known.add(table + "." + column)));

        assertThat(jdbc.queryForList("SELECT LOWER(CONCAT(table_name, '.', column_name))"
            + " FROM information_schema.columns WHERE LOWER(table_schema) = 'public'"
            + " AND LOWER(column_name) IN ('user_id', 'trainer_id', 'member_id', 'actor_id', 'recipient_id',"
            + " 'reporter_user_id', 'actor_user_id', 'target_user_id')", String.class))
            .containsExactlyInAnyOrderElementsOf(known);
    }

    // ---------------------------------------------------------------- helpers

    private String verifiedTicket(String provider, String subject) throws Exception {
        String ticket = ticket(provider);
        MockHttpSession session = new MockHttpSession();
        MockHttpServletResponse opened = open(ticket, session);
        assertThat(opened.getStatus()).isEqualTo(303);
        assertThat(opened.getHeader("Location")).isEqualTo("/oauth2/authorization/" + provider);
        authorize(provider, session);

        OAuth2User proof = socialLogin(provider, subject, session);
        assertThat(proof).isInstanceOf(OwnerLinkSession.Proof.class);
        MockHttpServletResponse response = new MockHttpServletResponse();
        successHandler.onAuthenticationSuccess(new MockHttpServletRequest(), response,
            new OAuth2AuthenticationToken(proof, proof.getAuthorities(), provider));
        assertThat(response.getRedirectedUrl()).isEqualTo("http://localhost:3000/my?ownerLink=verified");
        return ticket;
    }

    private String ticket(String provider) throws Exception {
        MockHttpServletResponse response = start(provider, jwt);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).matches("\\{\"ticket\":\"[0-9a-f]{64}\"}");
        return response.getContentAsString().substring(11, 75);
    }

    private MockHttpServletResponse start(String provider, String token) throws Exception {
        return mockMvc.perform(authorized(post(API + "/" + provider + "/start"), token)).andReturn().getResponse();
    }

    private MockHttpServletResponse open(String ticket) throws Exception {
        return open(ticket, new MockHttpSession());
    }

    private MockHttpServletResponse open(String ticket, MockHttpSession session) throws Exception {
        return mockMvc.perform(post(API + "/open").session(session)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("ticket", ticket)).andReturn().getResponse();
    }

    private int confirm(String provider, String ticket, String token) throws Exception {
        return status(post(API + "/" + provider + "/confirm").contentType(MediaType.APPLICATION_JSON)
            .content("{\"ticket\":\"" + ticket + "\"}"), token);
    }

    private String providers(String token) throws Exception {
        return mockMvc.perform(authorized(get(API + "/providers"), token)).andReturn().getResponse()
            .getContentAsString();
    }

    private int status(MockHttpServletRequestBuilder request, String token) throws Exception {
        return mockMvc.perform(authorized(request, token)).andReturn().getResponse().getStatus();
    }

    private static MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) {
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    /** 실제 필터로 인증 요청을 만들고 state 를 돌려준다. */
    private String authorize(String provider, MockHttpSession session) throws Exception {
        String location = mockMvc.perform(get("/oauth2/authorization/" + provider).session(session))
            .andReturn().getResponse().getRedirectedUrl();
        return UriComponentsBuilder.fromUriString(location).build(true).getQueryParams().getFirst("state");
    }

    private String callback(String provider, String state, MockHttpSession session) throws Exception {
        return mockMvc.perform(get("/login/oauth2/code/" + provider).session(session)
            .param("error", "access_denied").param("state", state.replace("%3D", "=")))
            .andReturn().getResponse().getRedirectedUrl();
    }

    private OAuth2User socialLogin(String provider, String subject, MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        CustomOAuth2UserService service = new CustomOAuth2UserService(
            request, userRepository, socialAccountRepository, masterBootstrapService) {
            @Override
            protected OAuth2User fetchOAuth2User(OAuth2UserRequest userRequest) {
                Map<String, Object> profile = Map.of("sub", subject, "id", subject, "email",
                    UUID.randomUUID() + "@fitcore.test");
                List<SimpleGrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
                return "naver".equals(provider)
                    ? new DefaultOAuth2User(authorities, Map.of("response", profile), "response")
                    : new DefaultOAuth2User(authorities, profile, "sub");
            }
        };
        service.setOwnerLinks(ownerLinks);
        Instant now = Instant.now();
        return service.loadUser(new OAuth2UserRequest(registrations.findByRegistrationId(provider),
            new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "synthetic", now, now.plusSeconds(60))));
    }

    private void setClock(Clock clock) {
        ReflectionTestUtils.setField(context.getBean("ownerLinkTickets"), "clock", clock);
    }

    private String tokenFor(String userId, String socialAccountId) {
        PrincipalDetails principal =
            new PrincipalDetails(userRepository.findById(userId).orElseThrow(), Map.of(), socialAccountId);
        return tokenProvider.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }

    private String newUser() {
        return userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").name("synthetic").build()).getUserId();
    }

    private String attach(String userId, String provider, String subject) {
        String id = UUID.randomUUID().toString();
        jdbc.update("DELETE FROM social_accounts WHERE provider = ? AND provider_id = ?", provider, subject);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, userId, provider, subject);
        return id;
    }

    private String socialId(String subject) {
        return jdbc.queryForObject("SELECT id FROM social_accounts WHERE provider_id = ?", String.class, subject);
    }

    private String ownerOf(String subject) {
        return jdbc.queryForObject("SELECT user_id FROM social_accounts WHERE provider_id = ?", String.class, subject);
    }

    private List<Long> epochs(String userId) {
        return jdbc.queryForObject("SELECT access_epoch, min_token_epoch FROM user_profiles WHERE user_id = ?",
            (rs, row) -> List.of(rs.getLong(1), rs.getLong(2)), userId);
    }

    /** 회원의 지금 epoch 와 맞아 아직 유효한 트레이너 연결 수. */
    private Integer currentLinks(String memberId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links l JOIN user_profiles u ON u.user_id = l.member_id"
            + " AND u.access_epoch = l.member_epoch WHERE l.member_id = ? AND l.active_marker = 1",
            Integer.class, memberId);
    }

    private Map<String, Object> profile(String userId) {
        return jdbc.queryForMap("SELECT email, name, status, role, account_role, is_deleted, profile_version"
            + " FROM user_profiles WHERE user_id = ?", userId);
    }
}
