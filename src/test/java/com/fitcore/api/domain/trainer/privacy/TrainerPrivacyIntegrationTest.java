package com.fitcore.api.domain.trainer.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

@SpringBootTest(properties = {"fit.trainer.enabled=true", "fit.trainer.analytics-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@RecordApplicationEvents
class TrainerPrivacyIntegrationTest {

    private static final String CONSENTS = "/api/trainer/privacy/consents";
    private static final String REPORTS = "/api/trainer/privacy/reports";
    private static final LocalDate MONDAY = LocalDate.of(2027, 1, 4);
    private static final LocalDate WEDNESDAY = LocalDate.of(2027, 1, 6);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private TrainerConsent trainerConsent;
    @Autowired
    private PrivacyConsentService consentService;
    @Autowired
    private AiQualityHook hook;
    @Autowired
    private QualityReportService reportService;
    @Autowired
    private PrivacyRetentionService retentionService;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ApplicationEvents events;
    @MockitoBean
    private PrivacyAccess access;

    @BeforeEach
    void setUp() {
        for (String table : List.of("trainer_privacy_corrections", "trainer_privacy_consents",
            "trainer_privacy_consent_audit", "trainer_privacy_ai_daily", "trainer_privacy_ai_contributors",
            "trainer_privacy_reports")) {
            jdbc.update("DELETE FROM " + table);
        }
        when(access.activeMember(anyString())).thenReturn(true);
        when(access.epoch(anyString())).thenReturn(1L);
    }

    // ---------------------------------------------------------------- 동의

    @Test
    void nothingIsAllowedUntilEachPurposeIsGranted() {
        String user = newId();
        assertThat(trainerConsent.serviceAllowed(user)).isFalse();
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();

        assertStatus(HttpStatus.CONFLICT, () -> grant(user, ConsentPurpose.SENSITIVE));
        grant(user, ConsentPurpose.SERVICE);
        assertThat(trainerConsent.serviceAllowed(user)).isTrue();
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();

        grant(user, ConsentPurpose.SENSITIVE);
        assertThat(trainerConsent.sensitiveAllowed(user)).isTrue();
        assertThat(state(user, ConsentPurpose.QUALITY).granted()).isFalse();
        assertThat(trainerConsent.sensitiveAllowed(newId())).isFalse();
    }

    @Test
    void sharesMadeBeforeWithdrawalStayInvalidAfterConsentIsGivenAgain() {
        String user = newId();
        grant(user, ConsentPurpose.SERVICE);
        grant(user, ConsentPurpose.SENSITIVE);
        long shareEpoch = trainerConsent.sensitiveEpoch(user).orElseThrow();
        grant(user, ConsentPurpose.SENSITIVE); // 다시 눌러도 세대가 바뀌지 않는다.
        assertThat(trainerConsent.sensitiveAllowed(user, shareEpoch)).isTrue();

        consentService.withdraw(user, ConsentPurpose.SENSITIVE);
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();
        assertThat(trainerConsent.sensitiveAllowed(user, shareEpoch)).isFalse();
        assertThat(events.stream(ConsentWithdrawnEvent.class))
            .containsExactly(new ConsentWithdrawnEvent(user, ConsentPurpose.SENSITIVE, shareEpoch));

        grant(user, ConsentPurpose.SENSITIVE);
        assertThat(trainerConsent.sensitiveAllowed(user)).isTrue();
        assertThat(trainerConsent.sensitiveAllowed(user, shareEpoch)).isFalse();
    }

    @Test
    void withdrawingServiceAlsoWithdrawsSensitiveButNotQuality() {
        String user = newId();
        grant(user, ConsentPurpose.SERVICE);
        grant(user, ConsentPurpose.SENSITIVE);
        grant(user, ConsentPurpose.QUALITY);

        consentService.withdraw(user, ConsentPurpose.SERVICE);

        assertThat(events.stream(ConsentWithdrawnEvent.class).map(ConsentWithdrawnEvent::purpose))
            .containsExactly(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE);
        grant(user, ConsentPurpose.SERVICE);
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();
        assertThat(state(user, ConsentPurpose.QUALITY).granted()).isTrue();
    }

    @Test
    void restoredAccountDoesNotGetItsOldConsentBack() {
        String user = newId();
        grant(user, ConsentPurpose.SERVICE);
        grant(user, ConsentPurpose.SENSITIVE);
        long shareEpoch = trainerConsent.sensitiveEpoch(user).orElseThrow();

        when(access.activeMember(user)).thenReturn(false);
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();

        when(access.activeMember(user)).thenReturn(true); // 정지 후 복구: epoch 증가
        when(access.epoch(user)).thenReturn(3L);
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();
        assertThat(state(user, ConsentPurpose.SERVICE).reconsentRequired()).isTrue();

        grant(user, ConsentPurpose.SERVICE);
        grant(user, ConsentPurpose.SENSITIVE);
        assertThat(trainerConsent.sensitiveAllowed(user)).isTrue();
        assertThat(trainerConsent.sensitiveAllowed(user, shareEpoch)).isFalse();
    }

    @Test
    void consentToAnOlderNoticeIsNotValid() {
        String user = newId();
        assertStatus(HttpStatus.CONFLICT, () -> consentService.grant(user, ConsentPurpose.SERVICE, "old"));

        grant(user, ConsentPurpose.SERVICE);
        jdbc.update("UPDATE trainer_privacy_consents SET notice_version = 'old' WHERE user_id = ?", user);
        assertThat(trainerConsent.serviceAllowed(user)).isFalse();
        assertThat(state(user, ConsentPurpose.SERVICE).reconsentRequired()).isTrue();
    }

    @Test
    void renewingOnlyTheServiceConsentDoesNotReviveOldShares() {
        String user = newId();
        grant(user, ConsentPurpose.SERVICE);
        grant(user, ConsentPurpose.SENSITIVE);
        long shareEpoch = trainerConsent.sensitiveEpoch(user).orElseThrow();

        // SERVICE 안내문만 바뀐 상황
        jdbc.update("UPDATE trainer_privacy_consents SET notice_version = 'old' WHERE user_id = ? AND purpose = 'SERVICE'",
            user);
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();
        assertThat(state(user, ConsentPurpose.SENSITIVE).granted()).isFalse();

        grant(user, ConsentPurpose.SERVICE);
        assertThat(trainerConsent.serviceAllowed(user)).isTrue();
        assertThat(trainerConsent.sensitiveAllowed(user)).isFalse();
        assertThat(events.stream(ConsentWithdrawnEvent.class))
            .containsExactly(new ConsentWithdrawnEvent(user, ConsentPurpose.SENSITIVE, shareEpoch),
                new ConsentWithdrawnEvent(user, ConsentPurpose.SERVICE, 1));

        grant(user, ConsentPurpose.SENSITIVE);
        assertThat(trainerConsent.sensitiveAllowed(user)).isTrue();
        assertThat(trainerConsent.sensitiveAllowed(user, shareEpoch)).isFalse();
    }

    @Test
    void grantsAreLimitedPerDayButWithdrawalAlwaysWorks() {
        String user = newId();
        for (int i = 0; i < PrivacyConsentService.DAILY_GRANT_LIMIT; i++) {
            grant(user, ConsentPurpose.SERVICE);
            consentService.withdraw(user, ConsentPurpose.SERVICE);
        }
        assertThat(state(user, ConsentPurpose.SERVICE).granted()).isFalse();
        assertStatus(HttpStatus.TOO_MANY_REQUESTS, () -> grant(user, ConsentPurpose.SERVICE));
        assertThat(count("trainer_privacy_consent_audit")).isEqualTo(2 * PrivacyConsentService.DAILY_GRANT_LIMIT);
    }

    // ---------------------------------------------------------------- 품질 자료

    @Test
    void correctionsAreStoredOnlyWhileQualityConsentIsActive() {
        String user = newId();
        correct(user, Instant.now());
        assertThat(count("trainer_privacy_corrections")).isZero();

        grant(user, ConsentPurpose.QUALITY);
        correct(user, Instant.now().minusSeconds(60)); // 동의하기 전에 고친 것
        assertThat(count("trainer_privacy_corrections")).isZero();

        correct(user, afterGrant());
        correct(user, afterGrant()); // 같은 날 같은 유형
        assertThat(count("trainer_privacy_corrections")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT subject_key FROM trainer_privacy_corrections", String.class))
            .isNotEqualTo(user);

        consentService.withdraw(user, ConsentPurpose.QUALITY);
        assertThat(count("trainer_privacy_corrections")).isZero();
        correct(user, afterGrant()); // 철회 뒤 늦게 도착한 기록
        assertThat(count("trainer_privacy_corrections")).isZero();
    }

    @Test
    void qualityWithdrawalDropsPendingAndNewCorrectionsEvenWhenTheMemberOptsBackIn() throws Exception {
        String user = newId();
        String other = newId();
        grant(user, ConsentPurpose.QUALITY);
        grant(other, ConsentPurpose.QUALITY);
        correct(user, afterGrant());
        correct(other, afterGrant());
        String previousKey = qualityKey(user);
        assertThat(count("trainer_privacy_corrections")).isEqualTo(2);

        // 철회 전과 철회 중 발생했으나 재동의 후 커밋되어 큐에 들어가는 지연 기록.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            hook.recordCorrections(user, AiFeature.ROUTINE, Set.of(CorrectionType.REPS_CHANGED));
            consentService.withdraw(user, ConsentPurpose.QUALITY);
            assertThat(qualityKey(user)).isNull();
            assertThat(count("trainer_privacy_corrections")).isOne();
            hook.recordCorrections(user, AiFeature.ROUTINE, Set.of(CorrectionType.REST_CHANGED));
            grant(user, ConsentPurpose.QUALITY);
        });
        String newKey = qualityKey(user);
        assertThat(newKey).isNotNull().isNotEqualTo(previousKey);
        // 시간 조건을 통과하는 지연 기록도 동의 키가 바뀌었다면 저장할 수 없다.
        hook.saveCorrections(user, previousKey, AiFeature.ROUTINE, Set.of(CorrectionType.REPS_CHANGED), afterGrant());
        // 같은 작업 큐의 마지막 기록이 저장되면 그 앞의 지연 기록 판정도 모두 끝났다.
        hook.recordCorrections(user, AiFeature.ROUTINE, Set.of(CorrectionType.SET_COUNT_CHANGED));
        for (int i = 0; i < 100 && count("trainer_privacy_corrections") < 2; i++) {
            Thread.sleep(50);
        }
        assertThat(jdbc.queryForList("SELECT subject_key FROM trainer_privacy_corrections", String.class))
            .containsExactlyInAnyOrder(qualityKey(other), newKey);
        assertThat(jdbc.queryForList("SELECT correction_type FROM trainer_privacy_corrections"
            + " WHERE subject_key = ?", String.class, newKey)).containsExactly("SET_COUNT_CHANGED");
    }

    private String qualityKey(String user) {
        return jdbc.queryForObject("SELECT subject_key FROM trainer_privacy_consents"
            + " WHERE user_id = ? AND purpose = 'QUALITY'", String.class, user);
    }

    @Test
    void publicHookStoresCallsInTheBackgroundAndIgnoresTheDemoUser() throws Exception {
        hook.recordCall(JwtFilter.DEMO_USER_ID, AiFeature.DIET, GenerationStatus.success, StatusReasonCode.none, 10);
        hook.recordCall(newId(), AiFeature.DIET, GenerationStatus.fallback, null, 10);
        for (int i = 0; i < 100 && count("trainer_privacy_ai_daily") == 0; i++) {
            Thread.sleep(50);
        }
        assertThat(jdbc.queryForList("SELECT reason_code FROM trainer_privacy_ai_daily WHERE feature = 'DIET'",
            String.class)).containsExactly("unknown_ai_error");
    }

    @Test
    void correctionsAreStoredOnlyAfterTheCallersTransactionCommits() throws Exception {
        String user = newId();
        grant(user, ConsentPurpose.QUALITY);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(status -> {
            hook.recordCorrections(user, AiFeature.ROUTINE, Set.of(CorrectionType.REPS_CHANGED));
            status.setRollbackOnly();
        });
        transaction.executeWithoutResult(status ->
            hook.recordCorrections(user, AiFeature.ROUTINE, Set.of(CorrectionType.REST_CHANGED)));

        for (int i = 0; i < 100 && count("trainer_privacy_corrections") == 0; i++) {
            Thread.sleep(50);
        }
        // 저장 스레드가 하나라 순서대로 처리한다. 롤백한 기록이 있었다면 먼저 저장됐을 것이다.
        assertThat(jdbc.queryForList("SELECT correction_type FROM trainer_privacy_corrections", String.class))
            .containsExactly("REST_CHANGED");
    }

    @Test
    void analyticsTablesHaveNoColumnsForIdentityOrContent() {
        assertThat(jdbc.queryForList("SELECT LOWER(column_name) FROM information_schema.columns"
            + " WHERE LOWER(table_name) IN ('trainer_privacy_ai_daily', 'trainer_privacy_ai_contributors',"
            + " 'trainer_privacy_corrections')", String.class))
            .containsOnly("metric_date", "feature", "outcome", "reason_code", "latency_bucket", "call_count",
                "contributors", "subject_key", "occurred_on", "correction_type");
    }

    // ---------------------------------------------------------------- 보고서

    @Test
    void callMetricsAppearOnlyFromTenPeople() {
        List<String> users = newIds(10);
        for (String user : users.subList(0, 9)) {
            call(user, GenerationStatus.success, StatusReasonCode.none, LatencyBucket.LT_1S);
        }
        for (int i = 0; i < 5; i++) {
            call(users.getFirst(), GenerationStatus.fallback, StatusReasonCode.ai_timeout, LatencyBucket.GE_30S);
        }

        // 14건이지만 9명
        QualityReport report = createReport(WEDNESDAY);
        assertThat(report.from()).isEqualTo("2027-01-04");
        assertThat(report.through()).isEqualTo("2027-01-05");
        assertThat(report.features()).allMatch(QualityReport.FeatureQuality::suppressed);
        assertThat(report.features().getFirst()).isEqualTo(new QualityReport.FeatureQuality(
            AiFeature.ROUTINE, true, null, null, null, null, null, List.of()));

        // 10명이 되면 기능은 보이지만, 한 명만 겪은 오류는 코드도 제안도 나오지 않는다.
        call(users.getLast(), GenerationStatus.success, StatusReasonCode.none, LatencyBucket.LT_1S);
        jdbc.update("DELETE FROM trainer_privacy_reports");
        report = createReport(WEDNESDAY);
        assertThat(report.features().getFirst()).isEqualTo(new QualityReport.FeatureQuality(
            AiFeature.ROUTINE, false, 15L, 33, 0, LatencyBucket.LT_1S, LatencyBucket.GE_30S, List.of()));
        assertThat(report.features().subList(1, report.features().size()))
            .allMatch(QualityReport.FeatureQuality::suppressed);
        assertThat(report.testSuggestions()).isEmpty();

        // 10명이 같은 오류를 겪으면 보인다.
        for (String user : users.subList(1, 10)) {
            call(user, GenerationStatus.fallback, StatusReasonCode.ai_timeout, LatencyBucket.GE_30S);
        }
        jdbc.update("DELETE FROM trainer_privacy_reports");
        report = createReport(WEDNESDAY);
        assertThat(report.features().getFirst().errorCodes())
            .containsExactly(new QualityReport.CodeCount(StatusReasonCode.ai_timeout, 14));
        assertThat(report.testSuggestions())
            .containsExactly(RegressionSuggestions.forCode(StatusReasonCode.ai_timeout));
    }

    @Test
    void correctionsAppearOnlyFromTenConsentingPeople() {
        List<String> users = newIds(10);
        users.forEach(user -> grant(user, ConsentPurpose.QUALITY));
        Instant occurredAt = afterGrant();
        LocalDate today = LocalDate.ofInstant(occurredAt, PrivacyPolicy.KST).plusDays(1);

        users.subList(0, 9).forEach(user -> correct(user, occurredAt));
        assertThat(createReport(today).corrections()).isEmpty();

        correct(users.getLast(), occurredAt);
        jdbc.update("DELETE FROM trainer_privacy_reports");
        assertThat(createReport(today).corrections()).containsExactly(
            new QualityReport.CorrectionCount(AiFeature.ROUTINE, CorrectionType.SET_COUNT_CHANGED, 10));

        // 한 명이 정지되면 집계 전에 그 사람의 기록이 빠진다.
        when(access.activeMember(users.getFirst())).thenReturn(false);
        jdbc.update("DELETE FROM trainer_privacy_reports");
        assertThat(createReport(today).corrections()).isEmpty();
        assertThat(count("trainer_privacy_corrections")).isEqualTo(9);
    }

    @Test
    void reportWindowsNeverOverlapAndContinueAfterAMissedRun() {
        createReport(WEDNESDAY);
        assertThat(reportService.createReport(WEDNESDAY)).isFalse();

        QualityReport next = createReport(LocalDate.of(2027, 1, 11)); // 금요일 실행을 건너뛴 월요일
        assertThat(next.from()).isEqualTo("2027-01-06");
        assertThat(next.through()).isEqualTo("2027-01-10");
    }

    @Test
    void purgeRemovesOnlyExpiredData() {
        LocalDate day = LocalDate.of(2027, 2, 1); // 이용자 수는 날짜별로 메모리에서 세므로 다른 테스트와 겹치지 않게 한다.
        LocalDate reportDay = day.plusDays(2);
        String user = newId();
        grant(user, ConsentPurpose.QUALITY);
        userProfile(user);
        hook.saveCall(user, AiFeature.ROUTINE, GenerationStatus.success, StatusReasonCode.none, LatencyBucket.LT_1S, day);
        correct(user, afterGrant());
        jdbc.update("UPDATE trainer_privacy_corrections SET occurred_on = ?", day);
        createReport(reportDay);

        retentionService.purge(day.plusDays(PrivacyPolicy.RAW_RETENTION_DAYS));
        assertThat(count("trainer_privacy_ai_daily")).isEqualTo(1);
        assertThat(count("trainer_privacy_ai_contributors")).isEqualTo(1);
        assertThat(count("trainer_privacy_corrections")).isEqualTo(1);

        retentionService.purge(day.plusDays(PrivacyPolicy.RAW_RETENTION_DAYS + 1));
        assertThat(count("trainer_privacy_ai_daily")).isZero();
        assertThat(count("trainer_privacy_ai_contributors")).isZero();
        assertThat(count("trainer_privacy_corrections")).isZero();
        assertThat(count("trainer_privacy_reports")).isEqualTo(1);

        retentionService.purge(reportDay.plusDays(PrivacyPolicy.REPORT_RETENTION_DAYS + 1));
        assertThat(count("trainer_privacy_reports")).isZero();
        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", user);
    }

    @Test
    void purgeWithdrawsClosedAccountsAndRemovesDeletedOnes() {
        String user = newId();
        userProfile(user);
        grant(user, ConsentPurpose.SERVICE);
        grant(user, ConsentPurpose.QUALITY);
        correct(user, afterGrant());
        LocalDate today = LocalDate.now(PrivacyPolicy.KST);

        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", user);
        retentionService.purge(today);
        assertThat(count("trainer_privacy_corrections")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents WHERE granted = 1",
            Integer.class)).isZero();
        assertThat(count("trainer_privacy_consent_audit")).isEqualTo(4);

        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", user);
        retentionService.purge(today);
        assertThat(count("trainer_privacy_consents")).isZero();
        assertThat(count("trainer_privacy_consent_audit")).isZero();
    }

    // ---------------------------------------------------------------- API

    @Test
    void consentApiStartsUncheckedAndRecordsOnlyTheConfirmedPurpose() throws Exception {
        String token = token();
        mockMvc.perform(get(CONSENTS)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(CONSENTS).header(JwtFilter.AUTHORIZATION_HEADER, token))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
            .andExpect(jsonPath("$.consents.length()").value(3))
            .andExpect(jsonPath("$.consents[0].purpose").value("SERVICE"))
            .andExpect(jsonPath("$.consents[0].notice.refusal").isNotEmpty())
            .andExpect(jsonPath("$.consents[0].granted").value(false))
            .andExpect(jsonPath("$.consents[1].granted").value(false))
            .andExpect(jsonPath("$.consents[2].granted").value(false));

        String version = ConsentPurpose.QUALITY.version();
        for (String body : List.of("{}", "{\"version\":\"" + version + "\"}",
            "{\"version\":\"" + version + "\",\"confirmed\":false}")) {
            putConsent(token, "QUALITY", body).andExpect(status().isBadRequest());
        }
        putConsent(token, "ALL", confirmed(version)).andExpect(status().isBadRequest());
        putConsent(token, "QUALITY", confirmed("old")).andExpect(status().isConflict());
        putConsent(token, "QUALITY", confirmed(version))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[0].granted").value(false))
            .andExpect(jsonPath("$.consents[1].granted").value(false))
            .andExpect(jsonPath("$.consents[2].granted").value(true))
            .andExpect(jsonPath("$.history[0].action").value("GRANTED"));
    }

    @Test
    void formerMemberCannotGrantButCanStillWithdraw() throws Exception {
        String token = token();
        putConsent(token, "SERVICE", confirmed(ConsentPurpose.SERVICE.version())).andExpect(status().isOk());

        when(access.activeMember(anyString())).thenReturn(false);
        doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireMember(anyString());
        putConsent(token, "SERVICE", confirmed(ConsentPurpose.SERVICE.version())).andExpect(status().isForbidden());
        mockMvc.perform(delete(CONSENTS + "/SERVICE").header(JwtFilter.AUTHORIZATION_HEADER, token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[0].reconsentRequired").value(false))
            .andExpect(jsonPath("$.history[0].action").value("WITHDRAWN"));
    }

    @Test
    void reportsRequireTheVerifiedAdminCheck() throws Exception {
        String token = token();
        createReport(WEDNESDAY);
        mockMvc.perform(get(REPORTS).header(JwtFilter.AUTHORIZATION_HEADER, token))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
            .andExpect(jsonPath("$[0].features[0].suppressed").value(true));

        doThrow(new BusinessException(ErrorCode.ACCESS_DENIED)).when(access).requireAdmin(anyString());
        mockMvc.perform(get(REPORTS).header(JwtFilter.AUTHORIZATION_HEADER, token)).andExpect(status().isForbidden());
    }

    // ---------------------------------------------------------------- helpers

    private void grant(String user, ConsentPurpose purpose) {
        consentService.grant(user, purpose, purpose.version());
    }

    private ConsentOverview.State state(String user, ConsentPurpose purpose) {
        return consentService.overview(user).consents().get(purpose.ordinal());
    }

    private void correct(String user, Instant occurredAt) {
        hook.saveCorrections(user, hook.currentSubject(user), AiFeature.ROUTINE,
            Set.of(CorrectionType.SET_COUNT_CHANGED), occurredAt);
    }

    private static Instant afterGrant() {
        return Instant.now().plusSeconds(1);
    }

    private void call(String user, GenerationStatus outcome, StatusReasonCode code, LatencyBucket latency) {
        hook.saveCall(user, AiFeature.ROUTINE, outcome, code, latency, MONDAY);
    }

    private QualityReport createReport(LocalDate today) {
        assertThat(reportService.createReport(today)).isTrue();
        return latestReport();
    }

    private QualityReport latestReport() {
        return reportService.recentReports("admin").getFirst();
    }

    private int count(String table) {
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return rows == null ? 0 : rows;
    }

    private void userProfile(String userId) {
        jdbc.update("INSERT INTO user_profiles (user_id, email) VALUES (?, ?)", userId, userId + "@fitcore.test");
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }

    private static List<String> newIds(int size) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            ids.add(newId());
        }
        return ids;
    }

    private static void assertStatus(HttpStatus expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(expected));
    }

    private org.springframework.test.web.servlet.ResultActions putConsent(String token, String purpose, String body)
        throws Exception {
        return mockMvc.perform(put(CONSENTS + "/" + purpose).header(JwtFilter.AUTHORIZATION_HEADER, token)
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String confirmed(String version) {
        return "{\"version\":\"" + version + "\",\"confirmed\":true}";
    }

    private String token() {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email("privacy-" + UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        return "Bearer " + tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))), null);
    }
}
