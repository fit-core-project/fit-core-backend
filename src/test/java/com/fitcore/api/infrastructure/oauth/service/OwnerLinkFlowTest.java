package com.fitcore.api.infrastructure.oauth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.OAuth2SuccessHandler;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;

/** 외부 제공자의 사용자 정보만 대체한다. 관리자·연결 대상 설정이 전혀 없는 상태이고 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = "CORS_ALLOWED_ORIGINS=http://localhost:3000")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OwnerLinkFlowTest {
    private static final String API = "/api/v1/auth/owner-link";
    private static final String POPULATE = "UPDATE user_profiles SET nickname = user_id WHERE user_id = ?";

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
    @Autowired
    private PlatformTransactionManager transactionManager;

    private final ObjectMapper json = new ObjectMapper();

    /** 소셜 로그인 하나로 가입한 계정. */
    private record Account(String userId, String provider, String subject, String socialId, String token) {
    }

    /** 로그인 제공자와 연결할 제공자의 모든 조합. */
    static Stream<Arguments> pairs() {
        List<String> all = List.of("google", "kakao", "naver");
        return all.stream().flatMap(login -> all.stream().filter(other -> !other.equals(login))
            .map(other -> Arguments.of(login, other)));
    }

    @AfterEach
    void restoreClock() {
        setClock(Clock.systemUTC());
    }

    // ---------------------------------------------------------------- 연결

    @ParameterizedTest
    @MethodSource("pairs")
    void newIdentityJoinsTheSignedInAccountAndSignsInToIt(String current, String other) throws Exception {
        Account me = account(current, 0);
        String subject = newSubject();
        String third = Stream.of("google", "kakao", "naver")
            .filter(each -> !each.equals(current) && !each.equals(other)).findFirst().orElseThrow();
        assertProviders(me.token(), List.of(other, third), current, List.of(current));
        long users = userRepository.count();

        String ticket = verifiedTicket(me, other, subject);
        assertThat(ownersOf(subject)).isEmpty(); // 확인만으로는 연결하지 않는다.
        assertThat(confirm(other, ticket, me.token())).isEqualTo("204");

        assertThat(ownersOf(subject)).containsExactly(me.userId());
        assertThat(userRepository.count()).isEqualTo(users);
        assertThat(epochs(me.userId())).containsExactly(0L, 0L);
        assertProviders(me.token(), List.of(third), current, List.of(current, other)); // 기존 로그인은 그대로 쓴다.
        PrincipalDetails login = (PrincipalDetails) socialLogin(other, subject, new MockHttpSession());
        assertThat(login.getUser().getUserId()).isEqualTo(me.userId());
        assertProviders(tokenFor(me.userId(), login.getSocialAccountId()), List.of(third), other, List.of(current, other));

        assertThat(confirm(other, ticket, me.token())).isEqualTo("403 ACCOUNT_ACCESS_DENIED");
        assertThat(start(other, me.token())).isEqualTo("409 INVALID_STATE");
    }

    @ParameterizedTest
    @MethodSource("pairs")
    void newerEmptyAccountGivesUpItsLoginAndKeepsItsRecords(String current, String other) throws Exception {
        Account me = account(current, 2);
        Account newer = account(other, 1);
        jdbc.update("UPDATE user_profiles SET access_epoch = 3 WHERE user_id = ?", me.userId());
        Map<String, Object> newerProfile = profile(newer.userId());

        assertThat(link(me, other, newer.subject())).isEqualTo("204");

        assertThat(ownersOf(newer.subject())).containsExactly(me.userId());
        assertThat(epochs(me.userId())).containsExactly(3L, 0L);
        assertThat(epochs(newer.userId())).containsExactly(1L, 1L);
        assertThat(profile(newer.userId())).isEqualTo(newerProfile);
        assertThat(status(get(API + "/providers"), newer.token())).startsWith("401");
        assertThat(status(get(API + "/providers"), me.token())).isEqualTo("200");
    }

    @ParameterizedTest
    @MethodSource("pairs")
    void olderEmptyAccountIsKeptBySwitchingToIt(String current, String other) throws Exception {
        Account me = account(current, 1);
        Account older = account(other, 2);

        assertThat(link(me, other, older.subject())).isEqualTo("409 REVERSE_REQUIRED");
        assertThat(ownersOf(older.subject())).containsExactly(older.userId());
        assertThat(epochs(older.userId())).containsExactly(0L, 0L);

        assertThat(link(older, current, me.subject())).isEqualTo("204");
        assertThat(ownersOf(me.subject())).containsExactly(older.userId());
        assertThat(ownersOf(older.subject())).containsExactly(older.userId());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        POPULATE,
        "UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?",
        "UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?",
        "INSERT INTO workout_sessions (workout_session_id, user_id, workout_date) VALUES (RANDOM_UUID(), ?, CURRENT_DATE)"})
    void populatedOrPrivilegedAccountKeepsItsIdAndRolesEvenWhenItIsNewer(String change) throws Exception {
        Account me = account("google", 1);
        Account older = account("kakao", 2);
        jdbc.update(change, me.userId());
        Map<String, Object> before = profile(me.userId());
        Map<String, Object> olderBefore = profile(older.userId());

        assertThat(link(me, "kakao", older.subject())).isEqualTo("204");

        assertThat(ownersOf(older.subject())).containsExactly(me.userId());
        assertThat(profile(me.userId())).isEqualTo(before);
        assertThat(profile(older.userId())).isEqualTo(olderBefore); // 권한이 다른 계정으로 번지지 않는다.
    }

    /** 제공자 확인 뒤에 바뀐 계정도 확정할 때 다시 본다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "UPDATE user_profiles SET nickname = user_id WHERE user_id = ? | REVERSE_REQUIRED",
        "UPDATE user_profiles SET body_weight_kg = 70 WHERE user_id = ? | REVERSE_REQUIRED",
        "UPDATE user_profiles SET profile_version = 2 WHERE user_id = ? | REVERSE_REQUIRED",
        "UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ? | REVERSE_REQUIRED",
        "UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ? | REVERSE_REQUIRED",
        "UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ? | REVERSE_REQUIRED",
        "INSERT INTO workout_sessions (workout_session_id, user_id, workout_date)"
            + " VALUES (RANDOM_UUID(), ?, CURRENT_DATE) | REVERSE_REQUIRED",
        "INSERT INTO trainer_pt_participants (user_id) VALUES (?) | REVERSE_REQUIRED",
        "INSERT INTO weight_equipment (equipment_id, user_id, gym_name, machine_alias, exercise_id, unit_kg, weights_kg,"
            + " created_at, updated_at) VALUES (RANDOM_UUID(), ?, 'gym', 'machine', '1', 2.5, '20,22.5',"
            + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP) | REVERSE_REQUIRED",
        "INSERT INTO weight_recommendations (recommendation_id, user_id, exercise_id, exploration, blocked,"
            + " engine_version, created_at)"
            + " VALUES (RANDOM_UUID(), ?, '1', 0, 0, 'synthetic', CURRENT_TIMESTAMP) | REVERSE_REQUIRED",
        "INSERT INTO weight_analytics_consents (user_id, enabled, access_epoch, changed_at)"
            + " VALUES (?, 1, 0, CURRENT_TIMESTAMP) | REVERSE_REQUIRED",
        "INSERT INTO social_accounts (id, user_id, provider, provider_id)"
            + " VALUES (RANDOM_UUID(), ?, 'naver', RANDOM_UUID()) | REVERSE_REQUIRED",
        // 그 계정으로 로그인해도 반대로 연결할 수 없으면 안내하지 않는다.
        "INSERT INTO social_accounts (id, user_id, provider, provider_id)"
            + " VALUES (RANDOM_UUID(), ?, 'kakao', RANDOM_UUID()) | LINK_CONFLICT",
        "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ? | LINK_CONFLICT",
        "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ? | LINK_CONFLICT"})
    void populatedPrivilegedOrInactiveAccountIsNeverMoved(String change, String whenEmpty) throws Exception {
        Account empty = account("kakao", 2);
        Account populated = account("kakao", 2);
        jdbc.update(POPULATE, populated.userId());
        Account other = account("google", 1);
        String fromEmpty = verifiedTicket(empty, "google", other.subject());
        String fromPopulated = verifiedTicket(populated, "google", other.subject());
        jdbc.update(change, other.userId());

        assertThat(confirm("google", fromEmpty, empty.token())).isEqualTo("409 " + whenEmpty);
        assertThat(confirm("google", fromPopulated, populated.token())).isEqualTo("409 LINK_CONFLICT");

        assertThat(ownersOf(other.subject())).containsExactly(other.userId());
        assertThat(epochs(other.userId())).containsExactly(0L, 0L);
        for (Account account : List.of(empty, populated)) {
            assertThat(socialAccountRepository.findByUserUserId(account.userId())).hasSize(1);
            assertThat(epochs(account.userId())).containsExactly(0L, 0L);
        }
    }

    @Test
    void linkingKeepsConsentsAndTrainerRelationshipsOfTheKeptAccount() throws Exception {
        Account me = account("kakao", 2);
        Account newer = account("google", 1);
        jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version)"
            + " VALUES (?, 'SERVICE', 1, 't')", me.userId());
        jdbc.update("UPDATE user_profiles SET access_epoch = 3 WHERE user_id = ?", me.userId());
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
            + " VALUES (?, ?, ?, 0, 3, CURRENT_TIMESTAMP)", UUID.randomUUID().toString(), newUser(), me.userId());

        assertThat(link(me, "google", newer.subject())).isEqualTo("204");
        assertThat(link(me, "naver", newSubject())).isEqualTo("204");
        assertThat(unlink("google", me.token())).isEqualTo("204");

        assertThat(currentLinks(me.userId())).isEqualTo(1);
        assertThat(epochs(me.userId())).containsExactly(3L, 0L);
        assertThat(jdbc.queryForObject("SELECT granted FROM trainer_privacy_consents WHERE user_id = ?",
            Integer.class, me.userId())).isEqualTo(1);
    }

    @Test
    void sameEmailNeverLinksOrMergesAccounts() throws Exception {
        Account me = account("google", 1);
        String email = userRepository.findById(me.userId()).orElseThrow().getEmail();
        String subject = newSubject();
        assertThatThrownBy(() -> socialLogin("kakao", subject, email, new MockHttpSession()))
            .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                e -> assertThat(e.getError().getErrorCode()).isEqualTo("explicit_link_required"));
        assertThat(ownersOf(subject)).isEmpty();

        assertThat(link(me, "kakao", subject)).isEqualTo("204");
        assertThat(((PrincipalDetails) socialLogin("kakao", subject, email, new MockHttpSession()))
            .getUser().getUserId()).isEqualTo(me.userId());
    }

    // ---------------------------------------------------------------- 해제

    @ParameterizedTest
    @MethodSource("pairs")
    void unlinkRemovesOnlyTheChosenLoginAndEndsItsSession(String current, String other) throws Exception {
        Account me = account(current, 0);
        Account bystander = account(other, 0);
        String subject = newSubject();
        assertThat(link(me, other, subject)).isEqualTo("204");
        String otherToken = tokenFor(me.userId(), socialId(subject));
        String pending = ticket(Stream.of("google", "kakao", "naver")
            .filter(each -> !each.equals(current) && !each.equals(other)).findFirst().orElseThrow(), otherToken);

        assertThat(unlink(other, me.token())).isEqualTo("204");

        assertThat(ownersOf(subject)).isEmpty();
        assertThat(ownersOf(bystander.subject())).containsExactly(bystander.userId());
        assertThat(epochs(me.userId())).containsExactly(0L, 0L);
        assertThat(unlink(other, me.token())).isEqualTo("409 INVALID_STATE");
        // 해제한 로그인의 토큰은 만료 전이라도 일반 조회까지 모두 끝나고, 남은 로그인은 그대로 쓴다.
        assertThat(unlink(current, otherToken)).isEqualTo("401 U003");
        assertThat(start(other, otherToken)).isEqualTo("401 U003");
        assertThat(confirm(other, pending, otherToken)).isEqualTo("401 U003");
        for (String path : List.of("/api/profile/me", API + "/providers")) {
            assertThat(status(get(path), otherToken)).isEqualTo("401 U003");
            assertThat(status(get(path), me.token())).isEqualTo("200");
        }
        assertThat(ownersOf(me.subject())).containsExactly(me.userId());

        // 다시 로그인하면 연결이 되살아나지 않고 별도의 새 회원이 된다.
        assertThat(((PrincipalDetails) socialLogin(other, subject, new MockHttpSession())).getUser().getUserId())
            .isNotEqualTo(me.userId());
    }

    @Test
    void currentAndLastLoginsCannotBeUnlinked() throws Exception {
        Account me = account("kakao", 0);
        assertThat(unlink("kakao", me.token())).isEqualTo("403 UNLINK_FORBIDDEN"); // 마지막이자 지금 로그인
        assertThat(link(me, "google", newSubject())).isEqualTo("204");
        assertThat(unlink("kakao", me.token())).isEqualTo("403 UNLINK_FORBIDDEN");
        assertThat(unlink("naver", me.token())).isEqualTo("409 INVALID_STATE");
        assertThat(unlink("apple", me.token())).isEqualTo("403 ACCOUNT_ACCESS_DENIED");
        assertThat(socialAccountRepository.findByUserUserId(me.userId())).hasSize(2);
    }

    @RepeatedTest(3)
    void twoLoginsUnlinkingEachOtherLeaveOneBehind() throws Exception {
        Account me = account("kakao", 0);
        String subject = newSubject();
        assertThat(link(me, "google", subject)).isEqualTo("204");
        String googleToken = tokenFor(me.userId(), socialId(subject));

        List<String> results = inParallel(List.of(
            () -> unlink("google", me.token()), () -> unlink("kakao", googleToken)));

        assertThat(results).containsOnlyOnce("204");
        assertThat(socialAccountRepository.findByUserUserId(me.userId())).hasSize(1);
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void oldLoginMustSignInAgainAndDoesNotLoseItsTicket() throws Exception {
        Account me = account("google", 0);
        String subject = newSubject();
        String ticket = verifiedTicket(me, "kakao", subject);
        PrincipalDetails old = new PrincipalDetails(
            userRepository.findById(me.userId()).orElseThrow(), Map.of(), me.socialId()) {
            @Override
            public boolean hasFreshLogin() {
                return false;
            }
        };
        var stale = authentication(new UsernamePasswordAuthenticationToken(old, null, old.getAuthorities()));

        for (MockHttpServletRequestBuilder request : List.of(post(API + "/naver/start"), delete(API + "/google"),
            confirmRequest("kakao", ticket))) {
            assertThat(status(request.with(stale), null)).isEqualTo("403 REAUTH_REQUIRED");
        }
        assertThat(status(get(API + "/providers").with(stale), null)).isEqualTo("200");
        assertThat(ownersOf(subject)).isEmpty();
        assertThat(confirm("kakao", ticket, me.token())).isEqualTo("204");
    }

    @Test
    void everythingButOpenNeedsAnActiveSocialLogin() throws Exception {
        Account me = account("google", 0);
        Account banned = account("google", 0);
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", banned.userId());
        for (MockHttpServletRequestBuilder request : List.of(get(API + "/providers"), post(API + "/kakao/start"),
            confirmRequest("kakao", "0".repeat(64)), delete(API + "/google"))) {
            assertThat(status(request, null)).startsWith("401");
        }
        assertThat(start("kakao", banned.token())).startsWith("401");
        assertThat(status(get(API + "/providers").with(user("member")), null)).isEqualTo("403 ACCOUNT_ACCESS_DENIED");
        for (String unsupported : List.of("apple", "GOOGLE", "open")) {
            assertThat(start(unsupported, me.token())).isEqualTo("403 ACCOUNT_ACCESS_DENIED");
        }

        // 어느 소셜로 로그인했는지 모르는 예전 토큰은 로그인은 되지만 연결을 바꾸지 못한다.
        assertThat(start("kakao", tokenFor(me.userId(), null))).isEqualTo("403 REAUTH_REQUIRED");
        // 다른 사람의 소셜 계정 ID를 적은 토큰은 로그인부터 되지 않는다.
        Account other = account("naver", 0);
        assertThat(start("kakao", tokenFor(me.userId(), other.socialId()))).isEqualTo("401 U003");
    }

    @Test
    void usersLinkTheSameProviderSideBySideWithoutSeeingEachOther() throws Exception {
        Account first = account("google", 0);
        Account second = account("google", 0);
        String firstSubject = newSubject();
        String secondSubject = newSubject();
        String firstTicket = verifiedTicket(first, "kakao", firstSubject);
        String secondTicket = verifiedTicket(second, "kakao", secondSubject);

        assertThat(confirm("kakao", firstTicket, second.token())).isEqualTo("403 ACCOUNT_ACCESS_DENIED");
        assertThat(inParallel(List.of(() -> confirm("kakao", firstTicket, first.token()),
            () -> confirm("kakao", secondTicket, second.token())))).containsExactly("204", "204");

        assertThat(ownersOf(firstSubject)).containsExactly(first.userId());
        assertThat(ownersOf(secondSubject)).containsExactly(second.userId());
    }

    // ---------------------------------------------------------------- 티켓과 경합

    @Test
    void badOrUnverifiedOrReusedTicketsAreRefused() throws Exception {
        Account me = account("kakao", 0);
        String subject = newSubject();
        assertThat(open("0".repeat(64)).getStatus()).isEqualTo(403);
        assertThat(open("nope").getStatus()).isEqualTo(403);
        String ticket = ticket("google", me.token());
        assertThat(mockMvc.perform(post(API + "/open?ticket=" + ticket)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mockMvc.perform(post(API + "/open").contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .param("ticket", ticket).param("next", "x")).andReturn().getResponse().getStatus()).isEqualTo(403);
        assertThat(mockMvc.perform(post(API + "/open").contentType(MediaType.APPLICATION_JSON)
            .content("{}")).andReturn().getResponse().getStatus()).isEqualTo(415);

        assertThat(open(ticket).getStatus()).isEqualTo(303);
        assertThat(open(ticket).getStatus()).isEqualTo(403);
        assertThat(confirm("google", ticket, me.token())).startsWith("403"); // 확인 전. 이 시도로 티켓은 끝난다.
        assertThat(confirm("google", verifiedTicket(me, "google", subject) + "0", me.token())).startsWith("403");
        assertThat(confirm("naver", verifiedTicket(me, "google", subject), me.token())).startsWith("403");
        assertThat(ownersOf(subject)).isEmpty();
    }

    /** 공격자가 자기 티켓을 방문자의 브라우저로 열어 방문자의 소셜을 자기 계정에 붙이지 못한다. */
    @Test
    void anotherSiteCannotOpenATicketInTheVisitorsBrowser() throws Exception {
        String ticket = ticket("google", account("kakao", 0).token());
        for (String origin : List.of("https://evil.example", "null")) {
            MockHttpSession session = new MockHttpSession();
            assertThat(open(ticket, session, origin).getStatus()).isEqualTo(403);
            assertThat(session.getAttributeNames().hasMoreElements()).isFalse();
        }
        assertThat(open(ticket, new MockHttpSession(), "http://localhost:3000").getStatus()).isEqualTo(303);
    }

    @Test
    void expiredTicketsAreConflictsAndNeverBecomeANormalLogin() throws Exception {
        Account me = account("kakao", 0);
        String googleSubject = newSubject();
        MockHttpSession session = new MockHttpSession();
        open(ticket("google", me.token()), session, null);
        String verified = verifiedTicket(me, "naver", newSubject());
        long users = userRepository.count();
        setClock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(5)));

        assertThat(open(verified).getStatus()).isEqualTo(403);
        assertThat(confirm("naver", verified, me.token())).isEqualTo("409 INVALID_STATE");
        assertThatThrownBy(() -> socialLogin("google", googleSubject, session))
            .isInstanceOf(OAuth2AuthenticationException.class);
        assertThat(userRepository.count()).isEqualTo(users);
        assertThat(socialAccountRepository.findByUserUserId(me.userId())).hasSize(1);
    }

    @Test
    void proofFromAnotherProviderOrWithoutASubjectFails() throws Exception {
        Account me = account("kakao", 0);
        long users = userRepository.count();
        for (List<String> wrong : List.of(List.of("naver", newSubject()), List.of("google", "null"), List.of("google", " "))) {
            String ticket = ticket("google", me.token());
            MockHttpSession session = new MockHttpSession();
            open(ticket, session, null);
            assertThatThrownBy(() -> socialLogin(wrong.get(0), wrong.get(1), session))
                .isInstanceOf(OAuth2AuthenticationException.class);
            assertThat(confirm("google", ticket, me.token())).startsWith("403");
        }
        assertThat(userRepository.count()).isEqualTo(users);
        assertThat(socialAccountRepository.findByUserUserId(me.userId())).hasSize(1);
    }

    @Test
    void targetEpochChangeAndParallelConfirmsLinkAtMostOnce() throws Exception {
        Account me = account("kakao", 2);
        Account newer = account("google", 1);
        String stale = verifiedTicket(me, "google", newer.subject());
        jdbc.update("UPDATE user_profiles SET access_epoch = 1 WHERE user_id = ?", me.userId());
        assertThat(confirm("google", stale, me.token())).isEqualTo("409 INVALID_STATE");

        String ticket = verifiedTicket(me, "google", newer.subject());
        Callable<String> confirm = () -> confirm("google", ticket, me.token());
        assertThat(inParallel(List.of(confirm, confirm, confirm, confirm))).containsExactlyInAnyOrder(
            "204", "403 ACCOUNT_ACCESS_DENIED", "403 ACCOUNT_ACCESS_DENIED", "403 ACCOUNT_ACCESS_DENIED");
        assertThat(epochs(me.userId())).containsExactly(1L, 0L);
        assertThat(epochs(newer.userId())).containsExactly(1L, 1L);
    }

    /** 같은 소셜을 두 계정이 각각 확인받아도 한 계정에만 붙는다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oneIdentityEndsUpOnExactlyOneAccount(boolean registered) throws Exception {
        Account first = account("kakao", 3);
        Account second = account("naver", 3);
        String subject = registered ? account("google", 1).subject() : newSubject();
        String firstTicket = verifiedTicket(first, "google", subject);
        String secondTicket = verifiedTicket(second, "google", subject);

        List<String> results = inParallel(List.of(() -> confirm("google", firstTicket, first.token()),
            () -> confirm("google", secondTicket, second.token())));

        assertThat(results).containsOnlyOnce("204");
        assertThat(results).filteredOn(result -> !"204".equals(result)).singleElement().asString().startsWith("409");
        assertThat(ownersOf(subject)).hasSize(1).containsAnyOf(first.userId(), second.userId());
    }

    @Test
    void providerDenialReturnsToTheFrontendAndLeavesNormalLoginAlone() throws Exception {
        Account registered = account("google", 0);
        MockHttpSession session = new MockHttpSession();
        open(ticket("google", account("kakao", 0).token()), session, null);
        // 위조된 콜백은 진행 중인 확인을 일반 로그인으로 바꾸지 못한다.
        assertThat(callback("google", "forged", session)).endsWith("/my?ownerLink=failed");
        assertThat(callback("google", authorize("google", session), session)).endsWith("/my?ownerLink=failed");

        // 그만둔 뒤 다시 누른 일반 로그인은 기본 동작 그대로다.
        assertThat(callback("google", authorize("google", session), session)).isEqualTo("/login?error");
        assertThat(mockMvc.perform(get("/login?error")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(socialLogin("google", registered.subject(), session)).isInstanceOf(PrincipalDetails.class);
    }

    /** 사용자 식별자를 담는 테이블이 새로 생기면 빈 계정 판단에 넣을지 정해야 한다. */
    @Test
    void everyTableWithAUserColumnIsCheckedOrKnowinglySkipped() throws Exception {
        Set<String> known = new TreeSet<>(Set.of("user_profiles.user_id", "social_accounts.user_id",
            "ai_request_limits.user_id", "account_audit_logs.actor_user_id", "account_audit_logs.target_user_id",
            // 가입 동의 기록은 그 계정에 그대로 남는 영수증이라 연결을 막는 계정 데이터로 보지 않는다.
            "signup_agreements.user_id",
            // 로그인만 해도 생긴다. 빈 계정인지와 상관없다.
            "login_sessions.user_id", "auth_login_states.user_id",
            // 권한의 인증 앱과 이력. 권한 자체(delegation_grants)는 USER_RECORDS 로 확인한다.
            "delegation_mfa.user_id", "delegation_audit.actor_user_id", "delegation_audit.target_user_id",
            // 샌드박스의 합성 트레이너에게만 있고, 이미 확인하는 정원 행의 FK 없이는 존재할 수 없다.
            "trainer_sandbox_coach_fixture.trainer_id",
            // 빈 계정은 MEMBER 뿐이고 회원은 크레딧을 쓰지 못한다. 전 트레이너에게 남은 잔액은 소유자가 계속 보고 회수할 수 있다.
            "trainer_credit_accounts.trainer_id", "trainer_credit_charges.trainer_id",
            "trainer_credit_adjustments.trainer_id", "trainer_credit_adjustments.actor_id"));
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

    private Account account(String provider, int ageDays) {
        String userId = newUser();
        jdbc.update("UPDATE user_profiles SET created_at = ? WHERE user_id = ?",
            LocalDateTime.now().minusDays(ageDays), userId);
        String subject = newSubject();
        String socialId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            socialId, userId, provider, subject);
        return new Account(userId, provider, subject, socialId, tokenFor(userId, socialId));
    }

    private String link(Account account, String provider, String subject) throws Exception {
        return confirm(provider, verifiedTicket(account, provider, subject), account.token());
    }

    private String verifiedTicket(Account account, String provider, String subject) throws Exception {
        String ticket = ticket(provider, account.token());
        MockHttpSession session = new MockHttpSession();
        MockHttpServletResponse opened = open(ticket, session, null);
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

    private String ticket(String provider, String token) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(authorized(post(API + "/" + provider + "/start"), token))
            .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).matches("\\{\"ticket\":\"[0-9a-f]{64}\"}");
        return response.getContentAsString().substring(11, 75);
    }

    private String start(String provider, String token) throws Exception {
        return status(post(API + "/" + provider + "/start"), token);
    }

    private MockHttpServletResponse open(String ticket) throws Exception {
        return open(ticket, new MockHttpSession(), null);
    }

    private MockHttpServletResponse open(String ticket, MockHttpSession session, String origin) throws Exception {
        MockHttpServletRequestBuilder request = post(API + "/open").session(session)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("ticket", ticket);
        if (origin != null) {
            request.header(HttpHeaders.ORIGIN, origin);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private String confirm(String provider, String ticket, String token) throws Exception {
        return status(confirmRequest(provider, ticket), token);
    }

    private static MockHttpServletRequestBuilder confirmRequest(String provider, String ticket) {
        return post(API + "/" + provider + "/confirm").contentType(MediaType.APPLICATION_JSON)
            .content("{\"ticket\":\"" + ticket + "\"}");
    }

    private String unlink(String provider, String token) throws Exception {
        return status(delete(API + "/" + provider), token);
    }

    private void assertProviders(String token, List<String> unlinked, String current, List<String> linked)
        throws Exception {
        MockHttpServletResponse response =
            mockMvc.perform(authorized(get(API + "/providers"), token)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode expected = json.valueToTree(Map.of("providers", unlinked.stream().sorted().toList(),
            "currentProvider", current, "linkedProviders", linked.stream().sorted().toList(),
            "owner", false)); // 이 프로필에는 소유자 설정이 없다.
        assertThat(json.readTree(response.getContentAsString())).isEqualTo(expected);
    }

    /** "상태" 또는 "상태 오류코드". */
    private String status(MockHttpServletRequestBuilder request, String token) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(authorized(request, token)).andReturn().getResponse();
        String body = response.getContentAsString();
        JsonNode code = response.getStatus() >= 400 && !body.isEmpty() ? json.readTree(body).get("code") : null;
        return response.getStatus() + (code == null ? "" : " " + code.asText());
    }

    private static MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String token) {
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private static List<String> inParallel(List<Callable<String>> actions) throws Exception {
        CyclicBarrier start = new CyclicBarrier(actions.size());
        ExecutorService pool = Executors.newFixedThreadPool(actions.size());
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> action : actions) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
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
        return socialLogin(provider, subject, UUID.randomUUID() + "@fitcore.test", session);
    }

    private OAuth2User socialLogin(String provider, String subject, String email, MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        CustomOAuth2UserService service = new CustomOAuth2UserService(
            request, userRepository, socialAccountRepository, masterBootstrapService) {
            @Override
            protected OAuth2User fetchOAuth2User(OAuth2UserRequest userRequest) {
                Map<String, Object> profile = Map.of("sub", subject, "id", subject, "email", email,
                    "kakao_account", Map.of("email", email));
                List<SimpleGrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
                return "naver".equals(provider)
                    ? new DefaultOAuth2User(authorities, Map.of("response", profile), "response")
                    : new DefaultOAuth2User(authorities, profile, "sub");
            }
        };
        service.setOwnerLinks(ownerLinks);
        InvitedLogin.prepare(service, provider, session);
        Instant now = Instant.now();
        OAuth2UserRequest userRequest = new OAuth2UserRequest(registrations.findByRegistrationId(provider),
            new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "synthetic", now, now.plusSeconds(60)));
        return new TransactionTemplate(transactionManager).execute(status -> service.loadUser(userRequest));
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

    private static String newSubject() {
        return "S-" + UUID.randomUUID();
    }

    private String socialId(String subject) {
        return jdbc.queryForObject("SELECT id FROM social_accounts WHERE provider_id = ?", String.class, subject);
    }

    private List<String> ownersOf(String subject) {
        return jdbc.queryForList("SELECT user_id FROM social_accounts WHERE provider_id = ?", String.class, subject);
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
        return jdbc.queryForMap("SELECT email, name, nickname, status, role, account_role, is_deleted, profile_version"
            + " FROM user_profiles WHERE user_id = ?", userId);
    }
}
