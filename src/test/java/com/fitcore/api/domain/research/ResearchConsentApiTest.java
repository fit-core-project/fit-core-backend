package com.fitcore.api.domain.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 실제 보안 필터 체인, Flyway, H2 로 확인한다. 모든 식별자는 합성 값이다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ResearchConsentApiTest {
    private static final String API = "/api/v1/research/consents";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private ResearchConsentService consents;

    private record Login(String userId, String token) {
    }

    @Test
    void nothingIsGrantedUntilAskedAndReadingDoesNotGrant() throws Exception {
        Login login = newLogin();

        for (int i = 0; i < 2; i++) {
            call(get(API), login).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.consents[*].purpose").value(contains("TRAINING", "NUTRITION", "RECOMMENDATION")))
                .andExpect(jsonPath("$.consents[*].granted").value(contains(false, false, false)))
                .andExpect(jsonPath("$.consents[*].available").value(contains(true, true, true)))
                .andExpect(jsonPath("$.consents[*].reconsentRequired").value(contains(false, false, false)))
                .andExpect(jsonPath("$.consents[0].version").value(ResearchPurpose.TRAINING.version()))
                .andExpect(jsonPath("$.consents[0].countedFrom").value(nullValue()))
                .andExpect(jsonPath("$.consents[0].notice.withdrawal").isNotEmpty())
                .andExpect(jsonPath("$.history").isEmpty());
        }
        assertThat(rows(login)).isZero();
    }

    @ParameterizedTest
    @EnumSource(ResearchPurpose.class)
    void eachPurposeIsGrantedAndWithdrawnOnItsOwn(ResearchPurpose purpose) throws Exception {
        Login login = newLogin();
        Login other = newLogin();
        for (ResearchPurpose each : ResearchPurpose.values()) {
            grant(other, each).andExpect(status().isOk());
        }

        grant(login, purpose).andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[?(@.granted == true)].purpose").value(contains(purpose.name())))
            .andExpect(jsonPath("$.history", hasSize(1)));
        for (ResearchPurpose each : ResearchPurpose.values()) {
            grant(login, each).andExpect(status().isOk());
        }
        call(delete(API + "/" + purpose), login).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.consents[?(@.granted == false)].purpose").value(contains(purpose.name())))
            .andExpect(jsonPath("$.consents[?(@.granted == false)].reconsentRequired").value(contains(false)));

        call(get(API), other).andExpect(jsonPath("$.consents[*].granted").value(contains(true, true, true)));
    }

    /** 다시 눌러도 처음 동의한 기록이 그대로이고, 철회한 뒤의 동의는 새 기록이라 예전 구간을 이어받지 않는다. */
    @Test
    void repeatingChangesNothingAndANewOptInStartsOver() throws Exception {
        Login login = newLogin();
        grant(login, ResearchPurpose.TRAINING);
        jdbc.update("UPDATE research_consents SET granted_at = '2020-01-01 00:00:00', counted_from = '2020-01-06'"
            + " WHERE user_id = ?", login.userId());

        grant(login, ResearchPurpose.TRAINING).andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[0].grantedAt").value("2020-01-01T00:00:00Z"))
            .andExpect(jsonPath("$.consents[0].countedFrom").value("2020-01-06"));
        assertThat(rows(login)).isOne();

        for (int i = 0; i < 2; i++) {
            call(delete(API + "/TRAINING"), login).andExpect(status().isOk())
                .andExpect(jsonPath("$.consents[0].granted").value(false))
                .andExpect(jsonPath("$.consents[0].grantedAt").value(nullValue()))
                .andExpect(jsonPath("$.history", hasSize(1)))
                .andExpect(jsonPath("$.history[0].endReason").value("USER"));
        }

        grant(login, ResearchPurpose.TRAINING).andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[0].granted").value(true))
            .andExpect(jsonPath("$.history", hasSize(2)))
            .andExpect(jsonPath("$.history[0].endedAt").value(nullValue()))
            .andExpect(jsonPath("$.history[1].countedFrom").value("2020-01-06"));
        LocalDate countedFrom = jdbc.queryForObject(
            "SELECT counted_from FROM research_consents WHERE user_id = ? AND ended_at IS NULL",
            LocalDate.class, login.userId());
        assertThat(countedFrom).isAfter(LocalDate.now(ResearchPolicy.KST));
        assertThat(countedFrom.getDayOfWeek()).isEqualTo(DayOfWeek.MONDAY);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "{}", "{\"version\":",
        "{\"version\":\"2026-12-29.1\"}",
        "{\"version\":\"2026-12-29.1\",\"confirmed\":false}",
        "{\"version\":\"\",\"confirmed\":true}",
        "{\"confirmed\":true}"
    })
    void anythingButAConfirmedVersionIsBadRequest(String body) throws Exception {
        Login login = newLogin();

        call(put(API + "/TRAINING").contentType(MediaType.APPLICATION_JSON).content(body), login)
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("C001"));

        assertThat(rows(login)).isZero();
    }

    @Test
    void unknownPurposesAndOtherNoticeVersionsAreRefused() throws Exception {
        Login login = newLogin();

        for (String path : List.of("/QUALITY", "/training")) {
            call(put(API + path).contentType(MediaType.APPLICATION_JSON).content(body("2026-12-29.1")), login)
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("C001"));
            call(delete(API + path), login).andExpect(status().isBadRequest());
        }
        call(put(API + "/TRAINING").contentType(MediaType.APPLICATION_JSON).content(body("2026-12-28.1")), login)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HTTP_409"));
        assertThat(rows(login)).isZero();
    }

    @Test
    void everyConsentRequestNeedsALogin() throws Exception {
        mockMvc.perform(get(API)).andExpect(status().isUnauthorized());
        mockMvc.perform(put(API + "/TRAINING").contentType(MediaType.APPLICATION_JSON).content(body("2026-12-29.1")))
            .andExpect(status().isUnauthorized());
        mockMvc.perform(delete(API + "/TRAINING")).andExpect(status().isUnauthorized());
    }

    /** 정지했다가 복구하거나 역할을 바꾸면 epoch 가 오른다. 안내문이 바뀐 경우도 화면에는 똑같이 보인다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?",
        "UPDATE research_consents SET notice_version = 'older' WHERE user_id = ?"
    })
    void aLapsedOptInHasNoEffectUntilTheMemberAgreesAgain(String change) throws Exception {
        Login login = newLogin();
        grant(login, ResearchPurpose.NUTRITION);

        jdbc.update(change, login.userId());

        call(get(API), login).andExpect(jsonPath("$.consents[1].granted").value(false))
            .andExpect(jsonPath("$.consents[1].reconsentRequired").value(true));
        grant(login, ResearchPurpose.NUTRITION).andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[1].granted").value(true))
            .andExpect(jsonPath("$.history[*].endReason").value(contains(null, "LAPSED")));
    }

    @Test
    void trainersCannotOptInButCanStillWithdrawAnEarlierOptIn() throws Exception {
        Login login = newLogin();
        grant(login, ResearchPurpose.TRAINING);
        jdbc.update("UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?", login.userId());

        call(get(API), login).andExpect(jsonPath("$.consents[*].available").value(contains(false, false, false)))
            .andExpect(jsonPath("$.consents[0].granted").value(false));
        grant(login, ResearchPurpose.NUTRITION).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("HTTP_403"));

        call(delete(API + "/TRAINING"), login).andExpect(status().isOk())
            .andExpect(jsonPath("$.history[0].endReason").value("USER"));
    }

    /** SandboxFilter 를 거치지 않아도 합성 계정에는 동의 행이 생기지 않는다. */
    @Test
    void aSyntheticSandboxAccountCanNeverOptIn() {
        Login login = newLogin();
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = 'MEMBER_1' WHERE user_id = ?",
            UUID.randomUUID().toString(), login.userId());

        for (ResearchPurpose purpose : ResearchPurpose.values()) {
            assertThatThrownBy(() -> consents.grant(login.userId(), purpose, purpose.version()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        }
        assertThat(rows(login)).isZero();
    }

    @Test
    void newOptInsAreLimitedPerDayButWithdrawingIsNot() throws Exception {
        Login login = newLogin();
        for (int i = 0; i < ResearchConsentService.DAILY_GRANT_LIMIT; i++) {
            consents.grant(login.userId(), ResearchPurpose.TRAINING, ResearchPurpose.TRAINING.version());
            consents.withdraw(login.userId(), ResearchPurpose.TRAINING);
        }

        grant(login, ResearchPurpose.TRAINING).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("HTTP_429"));

        call(delete(API + "/TRAINING"), login).andExpect(status().isOk());
        jdbc.update("UPDATE research_consents SET granted_at = '2020-01-01 00:00:00' WHERE user_id = ?", login.userId());
        grant(login, ResearchPurpose.TRAINING).andExpect(status().isOk());
    }

    @Test
    void deletingTheAccountDeletesItsOptIns() throws Exception {
        Login login = newLogin();
        grant(login, ResearchPurpose.TRAINING);
        assertThat(rows(login)).isOne();

        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", login.userId());

        assertThat(rows(login)).isZero();
    }

    private ResultActions grant(Login login, ResearchPurpose purpose) throws Exception {
        return call(put(API + "/" + purpose).contentType(MediaType.APPLICATION_JSON).content(body(purpose.version())),
            login);
    }

    private ResultActions call(MockHttpServletRequestBuilder request, Login login) throws Exception {
        return mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + login.token()));
    }

    private static String body(String version) {
        return "{\"version\":\"" + version + "\",\"confirmed\":true}";
    }

    private int rows(Login login) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM research_consents WHERE user_id = ?",
            Integer.class, login.userId());
    }

    private Login newLogin() {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), "synthetic-" + UUID.randomUUID());
        PrincipalDetails principal = new PrincipalDetails(user, Map.of(), socialAccountId);
        return new Login(user.getUserId(), tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null));
    }
}
