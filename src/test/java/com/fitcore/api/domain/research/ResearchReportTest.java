package com.fitcore.api.domain.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 주간 평균을 만들고 읽는 전체 경로. 실행하는 날과 관계없도록 2020년의 한 주를 쓴다. 지금 새로 하는 동의는 언제나 그 뒤다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ResearchReportTest {
    private static final LocalDate WEEK = LocalDate.of(2020, 1, 6);
    private static final LocalDate NEXT_MONDAY = WEEK.plusWeeks(1);
    private static final LocalDateTime DURING_WEEK = LocalDateTime.of(2020, 1, 8, 12, 0);
    private static final LocalDateTime BEFORE_WEEK = LocalDateTime.of(2020, 1, 4, 12, 0);
    /** 월요일 0시 KST */
    private static final LocalDateTime WEEK_START_UTC = LocalDateTime.of(2020, 1, 5, 15, 0);
    private static final String REPORTS = "/api/v1/research/reports";
    private static final String EXPORT = REPORTS + "/export";
    private static final String DICTIONARY = "/api/v1/research/dictionary";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private NamedParameterJdbcTemplate namedJdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private ResearchConsentService consents;
    @Autowired
    private ResearchReportBuilder builder;
    @Autowired
    private ResearchScheduler scheduler;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    private ResearchAccess access;

    @BeforeEach
    void clear() {
        for (String table : List.of("research_reports", "research_consents", "workout_sets", "workout_sessions",
            "diet_logs", "weight_feedback", "weight_recommendations")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    // ---------------------------------------------------------------- 누구의 어떤 기록을 세는지

    @Test
    void tenOptedInMembersMakeAnAverageAndNineDoNot() {
        membersWithWorkouts(9);
        assertThat(createTraining()).hasSize(3).allMatch(ResearchReports.Metric::suppressed);

        membersWithWorkouts(1);
        jdbc.update("DELETE FROM research_reports");
        assertThat(createTraining()).hasSize(3)
            .allMatch(metric -> !metric.suppressed() && metric.contributors() == 10);
    }

    @Test
    void trainingAveragesUseOnlyWorkingSetsAndRecordedDurations() {
        List<String> members = membersWithWorkouts(10); // 다섯은 하루, 다섯은 사흘. 한 번에 본 세트 하나와 워밍업 하나
        assertThat(createTraining()).containsExactlyInAnyOrder(
            shown("workout_days", "days", "2.00"), shown("working_sets", "sets", "2.00"),
            shown("workout_minutes", "minutes", "45.00")); // 60분 다섯 명, 30분 다섯 명

        // 한 명이 시간을 적지 않으면 아홉 명이 되어 그 항목만 가린다.
        jdbc.update("UPDATE workout_sessions SET duration_min = NULL WHERE user_id = ?", members.getFirst());
        jdbc.update("DELETE FROM research_reports");
        assertThat(createTraining()).containsExactlyInAnyOrder(
            shown("workout_days", "days", "2.00"), shown("working_sets", "sets", "2.00"),
            new ResearchReports.Metric("workout_minutes", "minutes", true, null, null));
    }

    static Stream<Arguments> reasonsNotToCount() {
        return Stream.of(
            excluded("never opted in", "DELETE FROM research_consents WHERE user_id = ?"),
            excluded("opted in to another purpose", "UPDATE research_consents SET purpose = 'NUTRITION' WHERE user_id = ?"),
            excluded("opted in during the week", "UPDATE research_consents SET counted_from = '2020-01-13' WHERE user_id = ?"),
            excluded("agreed to an older notice", "UPDATE research_consents SET notice_version = 'older' WHERE user_id = ?"),
            excluded("was suspended and restored", "UPDATE user_profiles SET access_epoch = access_epoch + 2 WHERE user_id = ?"),
            excluded("is suspended", "UPDATE user_profiles SET status = 'SUSPENDED' WHERE user_id = ?"),
            excluded("became a trainer", "UPDATE user_profiles SET account_role = 'TRAINER' WHERE user_id = ?"),
            excluded("left", "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?"),
            excluded("is a sandbox account", "UPDATE user_profiles SET sandbox_owner_id = 'synthetic-owner',"
                + " sandbox_persona = 'MEMBER_1' WHERE user_id = ?"),
            excluded("entered the record before the week", "UPDATE workout_sessions SET created_at = '2020-01-05 00:00:00'"
                + " WHERE user_id = ?"),
            excluded("entered an older workout later", "UPDATE workout_sessions SET workout_date = '2020-01-05'"
                + " WHERE user_id = ?"),
            excluded("trained after the week", "UPDATE workout_sessions SET workout_date = '2020-01-13' WHERE user_id = ?"));
    }

    private static Arguments excluded(String reason, String change) {
        return Arguments.of(reason, change);
    }

    @ParameterizedTest(name = "the tenth member {0}")
    @MethodSource("reasonsNotToCount")
    void aMemberWhoMayNotBeCountedDoesNotFillTheCohort(String reason, String change) {
        List<String> members = membersWithWorkouts(10);
        assertThat(jdbc.update(change, members.getLast())).isPositive();

        assertThat(createTraining()).hasSize(3).allMatch(ResearchReports.Metric::suppressed)
            .allMatch(metric -> metric.contributors() == null && metric.mean() == null);
    }

    @Test
    void withdrawingTakesEffectAtOnceAndANewOptInDoesNotBringOldRecordsBack() {
        String member = membersWithWorkouts(10).getLast();

        consents.withdraw(member, ResearchPurpose.TRAINING);
        assertThat(createTraining()).allMatch(ResearchReports.Metric::suppressed);

        consents.grant(member, ResearchPurpose.TRAINING, ResearchPurpose.TRAINING.version());
        jdbc.update("DELETE FROM research_reports");
        assertThat(createTraining()).allMatch(ResearchReports.Metric::suppressed);
    }

    @Test
    void nutritionAveragesLimitExtremeValuesAndIgnoreDeletedRecords() {
        List<String> members = optedIn(10, ResearchPurpose.NUTRITION);
        for (int i = 0; i < 10; i++) {
            String user = members.get(i);
            if (i == 0) {
                diet(user, 0, 90_000, "50", false); // 하루 6000 으로 자른다
                diet(user, 1, 90_000, "50", false);
            } else if (i % 2 == 0) {
                diet(user, 0, 1000, "50", false);
                diet(user, 1, 1000, "50", false);
                diet(user, 2, 5000, "50", true);
            } else {
                diet(user, 0, 1500, null, false);
                diet(user, 0, 1500, null, false);
            }
        }

        assertThat(create(ResearchPurpose.NUTRITION)).containsExactlyInAnyOrder(
            shown("diet_log_days", "days", "1.50"),
            shown("kcal_per_logged_day", "kcal", "2500.00"), // (6000 + 4 * 1000 + 5 * 3000) / 10
            new ResearchReports.Metric("protein_per_logged_day", "g", true, null, null)); // 다섯 명뿐
    }

    @Test
    void recommendationAveragesUseTheKoreanWeekAndOnlyRecommendationsMadeInIt() {
        List<String> members = optedIn(10, ResearchPurpose.RECOMMENDATION);
        for (int i = 0; i < 10; i++) {
            String user = members.get(i);
            if (i % 2 == 0) {
                recommendation(user, "ACCEPTED", WEEK_START_UTC, WEEK_START_UTC);
                recommendation(user, "ACCEPTED", WEEK_START_UTC, WEEK_START_UTC.plusDays(7).minusSeconds(1));
                recommendation(user, "ACCEPTED", WEEK_START_UTC, WEEK_START_UTC.plusDays(7)); // 다음 주
            } else {
                recommendation(user, "REJECTED", WEEK_START_UTC, WEEK_START_UTC.plusDays(1));
                recommendation(user, "ACCEPTED", WEEK_START_UTC.minusSeconds(1), WEEK_START_UTC); // 지난주의 추천
            }
        }

        assertThat(create(ResearchPurpose.RECOMMENDATION)).containsExactlyInAnyOrder(
            shown("recommendation_results", "results", "2.00"), // 1.5
            shown("recommendation_adopted", "percent", "50.00"));
    }

    // ---------------------------------------------------------------- 한 번만 만들고 바뀌지 않는다

    @Test
    void aStoredWeekNeverChangesAndIsDeletedAfterTheRetentionPeriod() {
        String member = membersWithWorkouts(10).getLast();
        scheduler.run(NEXT_MONDAY);
        List<Map<String, Object>> first = stored();
        assertThat(first).hasSize(4 * ResearchMetric.values().length); // 지난 4주
        assertThat(first).filteredOn(row -> row.get("CONTRIBUTORS") != null).hasSize(3)
            .allMatch(row -> row.get("WEEK_START").toString().equals(WEEK.toString()));

        // 다시 계산해 앞 보고서와 비교하면 나간 한 명이나 들어온 한 명이 드러난다.
        consents.withdraw(member, ResearchPurpose.TRAINING);
        membersWithWorkouts(5);
        assertThat(builder.create(ResearchPurpose.TRAINING, WEEK)).isFalse();
        scheduler.run(NEXT_MONDAY.plusDays(6));
        assertThat(stored()).isEqualTo(first);

        builder.purge(WEEK.plusDays(ResearchPolicy.REPORT_RETENTION_DAYS));
        assertThat(jdbc.queryForObject("SELECT MIN(week_start) FROM research_reports", LocalDate.class)).isEqualTo(WEEK);
        builder.purge(WEEK.plusDays(ResearchPolicy.REPORT_RETENTION_DAYS + 1));
        assertThat(stored()).isEmpty();
    }

    /** 철회가 끝났다고 답한 뒤에 그 회원이 들어간 보고서가 저장되면 안 된다. */
    @Test
    void withdrawingWaitsForAReportThatIsBeingCreated() throws Exception {
        String member = membersWithWorkouts(10).getLast();

        CompletableFuture<Void> withdrawal = new TransactionTemplate(transactionManager).execute(status -> {
            assertThat(builder.create(ResearchPurpose.TRAINING, WEEK)).isTrue();
            CompletableFuture<Void> started =
                CompletableFuture.runAsync(() -> consents.withdraw(member, ResearchPurpose.TRAINING));
            assertThatThrownBy(() -> started.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            return started;
        });

        withdrawal.get(10, TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM research_consents WHERE user_id = ? AND ended_at IS NULL",
            Integer.class, member)).isZero();
    }

    /** 정지와 탈퇴는 동의 행을 잠그지 않는다. 집계하는 사이에 일어나면 그 보고서를 버리고 다음에 다시 만든다. */
    @Test
    void aReportIsDroppedWhenAMemberIsSuspendedWhileItIsBeingCreated() {
        String member = membersWithWorkouts(10).getLast();
        NamedParameterJdbcTemplate suspending = new NamedParameterJdbcTemplate(jdbc) {
            @Override
            public int update(String sql, SqlParameterSource params) {
                CompletableFuture.runAsync(() -> jdbc.update(
                    "UPDATE user_profiles SET status = 'SUSPENDED' WHERE user_id = ?", member)).join();
                return super.update(sql, params);
            }
        };

        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
            new ResearchReportBuilder(suspending).create(ResearchPurpose.TRAINING, WEEK)))
            .isInstanceOf(ResearchReportBuilder.CohortChangedException.class);
        assertThat(stored()).isEmpty();

        assertThat(createTraining()).allMatch(ResearchReports.Metric::suppressed);
    }

    // ---------------------------------------------------------------- 읽기와 내려받기

    @Test
    void anAllowedReaderGetsTheSameStoredAveragesAsJsonAndCsvWithoutIdentifiers() throws Exception {
        String reader = newReader();
        doReturn(true).when(access).allowed(anyString());
        List<String> members = membersWithWorkouts(10);
        scheduler.run(NEXT_MONDAY);

        String json = call(REPORTS + "?purpose=TRAINING", reader).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.minContributors").value(10))
            .andExpect(jsonPath("$.reports.length()").value(4))
            .andExpect(jsonPath("$.reports[0].purpose").value("TRAINING"))
            .andExpect(jsonPath("$.reports[0].weekStart").value("2020-01-06"))
            .andExpect(jsonPath("$.reports[0].weekEnd").value("2020-01-12"))
            .andExpect(jsonPath("$.reports[0].noticeVersion").value(ResearchPurpose.TRAINING.version()))
            .andExpect(jsonPath("$.reports[0].metrics[1].metric").value("workout_days"))
            .andExpect(jsonPath("$.reports[0].metrics[1].contributors").value(10))
            .andExpect(jsonPath("$.reports[0].metrics[1].mean").value(2.0))
            .andExpect(jsonPath("$.reports[1].metrics[0].suppressed").value(true))
            .andReturn().getResponse().getContentAsString();

        String csv = call(EXPORT + "?purpose=TRAINING", reader).andExpect(status().isOk())
            .andExpect(content().contentType("text/csv;charset=UTF-8"))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("attachment")))
            .andReturn().getResponse().getContentAsString();
        assertThat(csv.split("\r\n")).hasSize(1 + 4 * 3).startsWith(
            "purpose,week_start,week_end,metric,unit,suppressed,contributors,mean,notice_version,dictionary_version",
            "TRAINING,2020-01-06,2020-01-12,working_sets,sets,false,10,2.00,2026-12-29.1,2026-12-29.1",
            "TRAINING,2020-01-06,2020-01-12,workout_days,days,false,10,2.00,2026-12-29.1,2026-12-29.1")
            .endsWith("TRAINING,2019-12-16,2019-12-22,workout_minutes,minutes,true,,,2026-12-29.1,2026-12-29.1");

        assertThat(json + csv).doesNotContain(members);
        assertThat(jdbc.queryForList("SELECT LOWER(column_name) FROM information_schema.columns"
            + " WHERE LOWER(table_name) = 'research_reports'", String.class)).containsExactlyInAnyOrder("purpose",
            "week_start", "metric", "unit", "contributors", "mean_value", "notice_version", "dictionary_version", "created_at");
        call(REPORTS, reader).andExpect(jsonPath("$.reports.length()").value(12));
        call(REPORTS + "?purpose=SLEEP", reader).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("C001"));
        call(DICTIONARY, reader).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.version").value(ResearchDictionary.VERSION))
            .andExpect(jsonPath("$.fields.length()").value(10))
            .andExpect(jsonPath("$.metrics.length()").value(ResearchMetric.values().length))
            .andExpect(jsonPath("$.metrics[0].purpose").value("TRAINING"));
    }

    /** 이 저장소에는 가드가 아직 없다. 합쳐진 뒤에도 연구 열람 권한을 받지 않은 회원에게는 같은 결과여야 한다. */
    @ParameterizedTest
    @ValueSource(strings = {REPORTS, EXPORT, DICTIONARY})
    void aLoginAloneNeverOpensTheAggregates(String path) throws Exception {
        mockMvc.perform(get(path)).andExpect(status().isUnauthorized());

        call(path, newReader()).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("HTTP_403"));
    }

    @ParameterizedTest
    @ValueSource(strings = {REPORTS, EXPORT, DICTIONARY})
    void accessRevokedWhileReadingReturnsNothing(String path) throws Exception {
        membersWithWorkouts(10);
        scheduler.run(NEXT_MONDAY);
        doReturn(true, false).when(access).allowed(anyString());

        String body = call(path, newReader()).andExpect(status().isForbidden())
            .andReturn().getResponse().getContentAsString();

        assertThat(body).contains("HTTP_403").doesNotContain("workout_days");
        verify(access, times(2)).allowed(anyString());
    }

    // ---------------------------------------------------------------- helpers

    private List<ResearchReports.Metric> createTraining() {
        return create(ResearchPurpose.TRAINING);
    }

    private List<ResearchReports.Metric> create(ResearchPurpose purpose) {
        assertThat(builder.create(purpose, WEEK)).isTrue();
        return jdbc.query("SELECT metric, unit, contributors, mean_value FROM research_reports WHERE purpose = ?",
            (rs, row) -> new ResearchReports.Metric(rs.getString("metric"), rs.getString("unit"),
                rs.getObject("contributors") == null, rs.getObject("contributors", Integer.class),
                rs.getBigDecimal("mean_value")), purpose.name());
    }

    private static ResearchReports.Metric shown(String metric, String unit, String mean) {
        return new ResearchReports.Metric(metric, unit, false, 10, new BigDecimal(mean));
    }

    private List<Map<String, Object>> stored() {
        return jdbc.queryForList("SELECT * FROM research_reports ORDER BY week_start, purpose, metric");
    }

    /** 실제 동의 경로로 넣은 뒤 날짜만 그 주 앞으로 옮긴다. */
    private List<String> optedIn(int size, ResearchPurpose purpose) {
        List<String> members = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            String user = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO user_profiles (user_id, email) VALUES (?, ?)", user, user + "@fitcore.test");
            consents.grant(user, purpose, purpose.version());
            assertThat(jdbc.update("UPDATE research_consents SET granted_at = ?, counted_from = ? WHERE user_id = ?",
                BEFORE_WEEK, WEEK, user)).isOne();
            members.add(user);
        }
        return members;
    }

    /** 번갈아 하루와 사흘 운동한 회원들. 하루마다 본 세트 하나와 워밍업 하나, 걸린 시간은 하루짜리 60분, 사흘짜리 30분. */
    private List<String> membersWithWorkouts(int size) {
        List<String> members = optedIn(size, ResearchPurpose.TRAINING);
        for (int i = 0; i < size; i++) {
            int days = i % 2 == 0 ? 1 : 3;
            for (int day = 0; day < days; day++) {
                String session = UUID.randomUUID().toString();
                jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, duration_min,"
                    + " created_at) VALUES (?, ?, ?, ?, ?)", session, members.get(i), WEEK.plusDays(day),
                    days == 1 ? 60 : 30, DURING_WEEK);
                for (String type : List.of("working", "warmup")) {
                    jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_name_snapshot,"
                        + " set_index, set_type, reps) VALUES (?, ?, 'synthetic', 1, ?, 5)",
                        UUID.randomUUID().toString(), session, type);
                }
            }
        }
        return members;
    }

    private void diet(String user, int day, int kcal, String protein, boolean deleted) {
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, food_name, kcal, protein_g, source, is_deleted,"
                + " created_at) VALUES (?, ?, ?, 'synthetic', ?, ?, 'manual', ?, ?)",
            UUID.randomUUID().toString(), user, WEEK.plusDays(day), kcal,
            protein == null ? null : new BigDecimal(protein), deleted, DURING_WEEK);
    }

    private void recommendation(String user, String decision, LocalDateTime createdAt, LocalDateTime recordedAt) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO weight_recommendations (recommendation_id, user_id, exercise_id, exploration, blocked,"
            + " engine_version, created_at) VALUES (?, ?, 'synthetic', 0, 0, 'synthetic', ?)", id, user, createdAt);
        jdbc.update("INSERT INTO weight_feedback (recommendation_id, decision, recorded_at) VALUES (?, ?, ?)",
            id, decision, recordedAt);
    }

    private ResultActions call(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .accept(MediaType.ALL));
    }

    private String newReader() {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), "synthetic-" + UUID.randomUUID());
        PrincipalDetails principal = new PrincipalDetails(user, Map.of(), socialAccountId);
        return tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }
}
