package com.fitcore.api.domain.trainer.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 보고서에는 지금 동의한 회원의 수정 기록과, 실제로 저장된 호출이 10명 이상 모인 항목만 나온다.
 * 실행하는 요일에 따라 결과가 바뀌지 않도록 날짜를 월요일 기록, 화요일 정리, 수요일 집계로 고정한다.
 */
@SpringBootTest(properties = {"fit.trainer.enabled=true", "fit.trainer.analytics-enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QualityConsentAggregateTest {

    private static final LocalDate MONDAY = LocalDate.of(2027, 1, 4);
    private static final LocalDate TUESDAY = LocalDate.of(2027, 1, 5);
    private static final LocalDate WEDNESDAY = LocalDate.of(2027, 1, 6);

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PrivacyConsentService consentService;
    @Autowired
    private AiQualityHook hook;
    @Autowired
    private QualityReportService reportService;
    @Autowired
    private PrivacyRetentionService retentionService;
    @Autowired
    private PrivacyAccessGate accessGate;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private DataSource dataSource;
    @MockitoBean
    private PrivacyAccess access;

    private final List<String> profiles = new ArrayList<>();

    @BeforeEach
    void setUp() {
        clearPrivacyTables();
        when(access.activeMember(anyString())).thenReturn(true);
        when(access.epoch(anyString())).thenReturn(1L);
    }

    @AfterEach
    void tearDown() {
        clearPrivacyTables();
        profiles.forEach(user -> jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", user));
    }

    @Test
    void correctionsOfADeletedAccountDoNotFillTheCohort() {
        List<String> members = consentingMembersWithCorrection(PrivacyPolicy.MIN_COHORT);
        assertThat(createReport().corrections()).containsExactly(members(PrivacyPolicy.MIN_COHORT));

        // 철회 처리를 거치지 않고 계정이 완전히 지워진 뒤 새벽 정리가 동의 행을 지운 상황.
        String deleted = members.getFirst();
        String deletedKey = hook.currentSubject(deleted);
        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", deleted);
        when(access.activeMember(deleted)).thenReturn(false);
        retentionService.purge(TUESDAY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents WHERE user_id = ?",
            Integer.class, deleted)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections WHERE subject_key = ?",
            Integer.class, deletedKey)).isZero();

        // 동의한 회원은 9명뿐이므로 인원도 제안도 나오지 않는다.
        QualityReport report = recreateReport();
        assertThat(report.corrections()).isEmpty();
        assertThat(report.testSuggestions()).isEmpty();

        // 새 회원이 들어와 10명이 되면 지워진 기록 없이 정확히 10으로 보인다.
        consentingMembersWithCorrection(1);
        assertThat(recreateReport().corrections()).containsExactly(members(PrivacyPolicy.MIN_COHORT));
    }

    @Test
    void consentGivenAgainDoesNotBringEarlierCorrectionsBackIntoTheReport() {
        List<String> members = consentingMembersWithCorrection(PrivacyPolicy.MIN_COHORT);
        String user = members.getFirst();
        String withdrawnKey = hook.currentSubject(user);

        consentService.withdraw(user, ConsentPurpose.QUALITY);
        grant(user);
        hook.saveCorrections(user, withdrawnKey, AiFeature.ROUTINE, Set.of(CorrectionType.SET_COUNT_CHANGED),
            afterGrant()); // 철회 전에 보낸 기록이 재동의 뒤에 도착
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections WHERE subject_key IN (?, ?)",
            Integer.class, withdrawnKey, hook.currentSubject(user))).isZero();
        assertThat(createReport().corrections()).isEmpty();

        correct(user); // 새 동의로 고친 것만 센다.
        assertThat(recreateReport().corrections()).containsExactly(members(PrivacyPolicy.MIN_COHORT));
    }

    @Test
    void runningAgainForTheSameDayKeepsTheFirstReport() {
        consentingMembersWithCorrection(PrivacyPolicy.MIN_COHORT);
        createReport();
        String first = payload();

        // 다시 집계해 앞 보고서와 비교하면 늘어난 한 명이 드러난다.
        consentingMembersWithCorrection(1);
        assertThat(reportService.createReport(WEDNESDAY)).isFalse();
        assertThat(reportService.createReport(TUESDAY)).isFalse(); // 이미 집계한 구간. 요일을 막는 것은 아니다.
        assertThat(payload()).isEqualTo(first);
    }

    @Test
    void storedReportContainsNoMemberIdentifiers() {
        List<String> members = consentingMembersWithCorrection(PrivacyPolicy.MIN_COHORT);
        List<String> identifiers = new ArrayList<>(members);
        members.forEach(user -> identifiers.add(hook.currentSubject(user)));

        createReport();

        assertThat(payload()).contains(CorrectionType.SET_COUNT_CHANGED.name()).doesNotContain(identifiers);
    }

    // ---------------------------------------------------------------- 저장 실패와 최소 인원

    @Test
    void peopleWhoseCallsWereNotSavedDoNotFillTheCohort() {
        FailingJdbc database = new FailingJdbc(dataSource);
        AiQualityHook flakyHook = hookOn(database);
        List<String> users = newIds(PrivacyPolicy.MIN_COHORT);

        database.failingTable = "trainer_privacy_ai_daily";
        users.subList(1, users.size()).forEach(user -> assertThatThrownBy(() -> timeout(flakyHook, user))
            .isInstanceOf(DataAccessException.class));
        database.failingTable = null;
        timeout(flakyHook, users.getFirst());

        // 저장된 호출은 한 사람 것뿐이다. 보이면 그 사람의 결과와 응답 시간이 그대로 드러난다.
        QualityReport report = createReport();
        assertThat(report.features()).allMatch(QualityReport.FeatureQuality::suppressed);
        assertThat(report.testSuggestions()).isEmpty();

        // 나머지 9명의 호출도 저장되면 보인다.
        users.subList(1, users.size()).forEach(user -> timeout(flakyHook, user));
        QualityReport.FeatureQuality routine = recreateReport().features().getFirst();
        assertThat(routine.suppressed()).isFalse();
        assertThat(routine.requests()).isEqualTo(PrivacyPolicy.MIN_COHORT);
        assertThat(routine.errorCodes()).containsExactly(
            new QualityReport.CodeCount(StatusReasonCode.ai_timeout, PrivacyPolicy.MIN_COHORT));
    }

    @Test
    void aPersonWhoseHeadcountFailedIsCountedOnTheirNextCall() {
        FailingJdbc database = new FailingJdbc(dataSource);
        AiQualityHook flakyHook = hookOn(database);
        List<String> users = newIds(PrivacyPolicy.MIN_COHORT);
        String last = users.getLast();
        users.subList(0, users.size() - 1).forEach(user -> timeout(flakyHook, user));

        database.failingTable = "trainer_privacy_ai_contributors";
        assertThatThrownBy(() -> timeout(flakyHook, last)).isInstanceOf(DataAccessException.class);
        database.failingTable = null;
        assertThat(createReport().features()).allMatch(QualityReport.FeatureQuality::suppressed);

        timeout(flakyHook, last);
        QualityReport.FeatureQuality routine = recreateReport().features().getFirst();
        assertThat(routine.suppressed()).isFalse();
        assertThat(routine.errorCodes()).extracting(QualityReport.CodeCount::code)
            .containsExactly(StatusReasonCode.ai_timeout);
    }

    /** 중간 순서와 마지막 순서의 저장 실패. 실패한 사람은 그날 다시 부르지 않는다. */
    @ParameterizedTest
    @ValueSource(ints = {4, 9})
    void aFailedHeadcountIsRepairedByAnyoneElsesNextCall(int failing) {
        FailingJdbc database = new FailingJdbc(dataSource);
        AiQualityHook flakyHook = hookOn(database);
        List<String> users = newIds(PrivacyPolicy.MIN_COHORT);
        for (String user : users) {
            if (user.equals(users.get(failing))) {
                database.failingTable = "trainer_privacy_ai_contributors";
                assertThatThrownBy(() -> timeout(flakyHook, user)).isInstanceOf(DataAccessException.class);
                database.failingTable = null;
            } else {
                timeout(flakyHook, user);
            }
        }

        timeout(flakyHook, users.getFirst()); // 이미 센 사람의 호출

        QualityReport.FeatureQuality routine = createReport().features().getFirst();
        assertThat(routine.suppressed()).isFalse();
        assertThat(routine.errorCodes()).extracting(QualityReport.CodeCount::code)
            .containsExactly(StatusReasonCode.ai_timeout);
    }

    // ---------------------------------------------------------------- helpers

    /** 인원은 메모리에서 세므로 다른 테스트와 섞이지 않게 훅을 따로 만든다. */
    private AiQualityHook hookOn(JdbcTemplate database) {
        return new AiQualityHook(database, transactionManager, accessGate, true, true);
    }

    private static void timeout(AiQualityHook target, String user) {
        target.saveCall(user, AiFeature.ROUTINE, GenerationStatus.fallback, StatusReasonCode.ai_timeout,
            LatencyBucket.GE_30S, MONDAY);
    }

    private static List<String> newIds(int size) {
        return Stream.generate(() -> UUID.randomUUID().toString()).limit(size).toList();
    }

    /** 한 테이블에 쓰는 동안만 일시적인 DB 오류를 낸다. */
    private static final class FailingJdbc extends JdbcTemplate {
        private String failingTable;

        FailingJdbc(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public int update(String sql, Object... args) {
            if (failingTable != null && sql.contains(failingTable)) {
                throw new TransientDataAccessResourceException("synthetic failure");
            }
            return super.update(sql, args);
        }
    }

    private List<String> consentingMembersWithCorrection(int size) {
        List<String> members = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            String user = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO user_profiles (user_id, email) VALUES (?, ?)", user, user + "@fitcore.test");
            profiles.add(user);
            grant(user);
            correct(user);
            members.add(user);
        }
        return members;
    }

    private void grant(String user) {
        consentService.grant(user, ConsentPurpose.QUALITY, ConsentPurpose.QUALITY.version());
    }

    /** 실제 저장 경로로 넣은 뒤 날짜만 월요일로 옮긴다. */
    private void correct(String user) {
        String subject = hook.currentSubject(user);
        hook.saveCorrections(user, subject, AiFeature.ROUTINE, Set.of(CorrectionType.SET_COUNT_CHANGED), afterGrant());
        assertThat(jdbc.update("UPDATE trainer_privacy_corrections SET occurred_on = ? WHERE subject_key = ?",
            MONDAY, subject)).isOne();
    }

    private static Instant afterGrant() {
        return Instant.now().plusSeconds(1);
    }

    private static QualityReport.CorrectionCount members(int count) {
        return new QualityReport.CorrectionCount(AiFeature.ROUTINE, CorrectionType.SET_COUNT_CHANGED, count);
    }

    private QualityReport createReport() {
        assertThat(reportService.createReport(WEDNESDAY)).isTrue();
        return reportService.recentReports("admin").getFirst();
    }

    private QualityReport recreateReport() {
        jdbc.update("DELETE FROM trainer_privacy_reports");
        return createReport();
    }

    /** 저장된 보고서가 정확히 하나일 때 그 원문. */
    private String payload() {
        return jdbc.queryForObject("SELECT payload FROM trainer_privacy_reports", String.class);
    }

    private void clearPrivacyTables() {
        for (String table : List.of("trainer_privacy_corrections", "trainer_privacy_consents",
            "trainer_privacy_consent_audit", "trainer_privacy_ai_daily", "trainer_privacy_ai_contributors",
            "trainer_privacy_reports")) {
            jdbc.update("DELETE FROM " + table);
        }
    }
}
