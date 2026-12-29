package com.fitcore.api.domain.weight.history;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.domain.user.request.UserProfileUpdateRequest;
import com.fitcore.api.domain.workout.request.WorkoutSessionRequest;
import com.fitcore.api.domain.workout.service.WorkoutSessionService;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 실제 스키마(Flyway, H2)와 실제 빈으로 확인한다. 외부 호출은 없다. */
@SpringBootTest
@ActiveProfiles("test")
class WeightHistoryServiceTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String BENCH = "30";
    /** KST 로는 3월 15일 0시, UTC 로는 아직 14일이다. */
    private static final Instant MIDNIGHT = Instant.parse("2026-03-14T15:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 3, 15);

    @Autowired WeightHistoryService service;
    @Autowired WorkoutSessionService workouts;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    private Clock original;
    private String member;
    private String other;

    @BeforeEach
    void signIn() {
        original = (Clock) ReflectionTestUtils.getField(service, "clock");
        ReflectionTestUtils.setField(service, "clock", Clock.fixed(MIDNIGHT, KST));
        member = register();
        other = register();
        as(member);
    }

    @AfterEach
    void signOut() {
        ReflectionTestUtils.setField(service, "clock", original);
        SecurityContextHolder.clearContext();
    }

    private String register() {
        return users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test")
            .nickname("member-" + UUID.randomUUID()).build()).getUserId();
    }

    private static void as(String userId) {
        SecurityContextHolder.getContext()
            .setAuthentication(new UsernamePasswordAuthenticationToken(userId, null, List.of()));
    }

    private String session(String userId, LocalDate date, String painAreas) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, current_pain_areas,"
            + " session_note) VALUES (?, ?, ?, ?, 'NOTE-MARKER')", id, userId, date, painAreas);
        return id;
    }

    private void set(String session, String exerciseId, int index, double kg, int reps) {
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, weight_kg, reps, rir, rest_sec, set_note)"
            + " VALUES (?, ?, 1, ?, 'NAME-MARKER', ?, ?, ?, 2, 120, 'NOTE-MARKER')",
            UUID.randomUUID().toString(), session, exerciseId, index, kg, reps);
    }

    private void profile(String userId, String column, String value) {
        jdbc.update("UPDATE user_profiles SET " + column + " = ? WHERE user_id = ?", value, userId);
    }

    private void checkIn(String userId, LocalDate date, int energy, int sleep, int soreness) {
        jdbc.update("INSERT INTO trainer_coaching_checkins (user_id, check_date, energy, sleep_quality, soreness,"
            + " updated_at) VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)", userId, date, energy, sleep, soreness);
    }

    private Map<String, Object> condition() {
        return map(service.current(BENCH).get("condition"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @Test
    void aMemberWithoutRecordsGetsEveryKeyAndNoInventedValue() {
        Map<String, Object> result = service.current(BENCH);
        assertThat(result).containsOnlyKeys("exerciseId", "goal", "movement", "kind", "unit", "history", "condition",
                "recent", "trend", "representative", "best", "muscle", "volume", "failures", "restSecMedian",
                "excludedSets28d", "baseline", "relativeStrength", "bodyWeightChangePct", "daysSinceLastWorkout",
                "notRecorded")
            .containsEntry("exerciseId", BENCH).containsEntry("goal", null).containsEntry("movement", "COMPOUND")
            .containsEntry("kind", "BENCH").containsEntry("unit", "KG").containsEntry("history", List.of())
            .containsEntry("baseline", null).containsEntry("relativeStrength", null)
            .containsEntry("daysSinceLastWorkout", null);
        Map<String, Object> condition = map(result.get("condition"));
        assertThat(condition).containsOnlyKeys("returning", "pain", "fatigued", "sameMuscleMaintained",
            "leanMassChangePct").containsEntry("leanMassChangePct", null);
        condition.remove("leanMassChangePct");
        assertThat(condition.values()).containsOnly(false);
        assertThat(original.getZone()).isEqualTo(KST);
    }

    @Test
    void anotherMembersRecordsNeverAppearInAnyValue() {
        Map<String, Object> empty = service.current(BENCH);
        String theirs = session(other, TODAY, "[\"chest\"]");
        set(theirs, BENCH, 1, 140, 5);
        set(theirs, "40", 2, 90, 5);
        profile(other, "pain_areas", "[{\"area\":\"chest\"}]");
        profile(other, "strength_baseline", "[{\"exerciseId\":\"30\",\"workingWeightKg\":130,\"reps\":5}]");
        profile(other, "experience_level", "beginner");
        checkIn(other, TODAY, 1, 1, 5);

        assertThat(service.current(BENCH)).isEqualTo(empty);
        as(other);
        assertThat(service.current(BENCH)).isNotEqualTo(empty).containsEntry("goal", "BEGINNER");
        assertThat(maps(service.current(BENCH).get("recent"))).hasSize(1);
    }

    /** 데모 계정은 여러 사람이 쓴다. */
    @Test
    void theSharedDemoAccountHasNoPersonalHistory() {
        String session = session(JwtFilter.DEMO_USER_ID, TODAY, "[\"chest\"]");
        try {
            set(session, BENCH, 1, 100, 5);
            as(JwtFilter.DEMO_USER_ID);
            assertThat(service.current(BENCH)).containsEntry("history", List.of())
                .containsEntry("daysSinceLastWorkout", null).containsEntry("kind", "BENCH");
        } finally {
            jdbc.update("DELETE FROM workout_sessions WHERE workout_session_id = ?", session);
        }
    }

    @Test
    void datesAreKoreanDatesAndFutureWorkoutsAreNotHistory() {
        set(session(member, TODAY.plusDays(1), null), BENCH, 1, 200, 5);
        set(session(member, TODAY, null), BENCH, 1, 80, 5);
        set(session(member, TODAY.minusDays(3), null), BENCH, 1, 75, 5);

        Map<String, Object> result = service.current(BENCH);
        assertThat(maps(result.get("history"))).extracting(session -> session.get("daysAgo")).containsExactly(0, 3);
        assertThat(maps(result.get("recent"))).extracting(set -> set.get("date"))
            .containsExactly("2026-03-15", "2026-03-12");
        assertThat(map(map(result.get("best")).get("allTime"))).containsEntry("weightKg", 80.0);
        assertThat(result).containsEntry("daysSinceLastWorkout", 0).containsEntry("restSecMedian", 120);
    }

    @Test
    void sessionsOfOneDayStayApartAndSetsKeepTheirOrder() {
        String morning = session(member, TODAY, null);
        String evening = session(member, TODAY, null);
        String created = "UPDATE workout_sessions SET created_at = ? WHERE workout_session_id = ?";
        jdbc.update(created, "2026-03-14 20:00:00", morning);
        jdbc.update(created, "2026-03-15 09:00:00", evening);
        set(morning, BENCH, 2, 62.5, 5);
        set(morning, BENCH, 1, 60, 8);
        set(evening, BENCH, 1, 70, 5);

        List<Map<String, Object>> history = maps(service.current(BENCH).get("history"));
        assertThat(history).hasSize(2);
        assertThat(maps(history.get(0).get("sets"))).extracting(set -> set.get("kg")).containsExactly(70.0);
        assertThat(maps(history.get(1).get("sets"))).extracting(set -> set.get("kg")).containsExactly(60.0, 62.5);
    }

    @Test
    void sameMuscleRecordsAreReferencesOnly() {
        set(session(member, TODAY.minusDays(5), null), "40", 1, 90, 5);
        set(session(member, TODAY.minusDays(4), null), "98", 1, 120, 5);

        Map<String, Object> result = service.current(BENCH);
        assertThat(result).containsEntry("history", List.of()).containsEntry("daysSinceLastWorkout", 4);
        assertThat(map(result.get("condition"))).containsEntry("sameMuscleMaintained", true)
            .containsEntry("returning", false);
        assertThat(map(map(map(result.get("volume")).get("muscle")).get("days7"))).containsEntry("sets", 1);
    }

    @Test
    void returningMeansNoWorkoutAtAllForFourWeeks() {
        assertThat(condition()).as("Never trained is not a return").containsEntry("returning", false);
        set(session(member, TODAY.minusDays(28), null), "98", 1, 120, 5);
        assertThat(condition()).containsEntry("returning", true);
        set(session(member, TODAY.minusDays(27), null), "98", 1, 120, 5);
        assertThat(condition()).containsEntry("returning", false);
    }

    @Test
    void painIsMarkedOnlyWhereThisExerciseIsAffected() {
        set(session(member, TODAY.minusDays(1), "[\"elbow\",\" \"]"), BENCH, 1, 80, 5);
        set(session(member, TODAY.minusDays(2), "[\"knees\"]"), BENCH, 1, 80, 5);
        profile(member, "pain_areas", "[{\"area\":\"knees\",\"note\":\"chest\"}]");

        Map<String, Object> result = service.current(BENCH);
        assertThat(maps(result.get("history"))).extracting(session -> maps(session.get("sets")).getFirst().get("pain"))
            .containsExactly(true, false);
        assertThat(map(result.get("condition"))).containsEntry("pain", false);
        profile(member, "pain_areas", "[{\"area\":\"shoulder\"}]");
        assertThat(condition()).containsEntry("pain", true);
    }

    @ParameterizedTest
    @CsvSource({"3,3,3,0,false", "2,3,3,0,true", "3,2,3,0,true", "3,3,4,0,true", "1,1,5,1,false"})
    void fatigueIsTodaysOwnCheckIn(int energy, int sleep, int soreness, int daysAgo, boolean fatigued) {
        checkIn(member, TODAY.minusDays(daysAgo), energy, sleep, soreness);
        assertThat(condition()).containsEntry("fatigued", fatigued);
    }

    /** 앱이 실제로 저장하는 경로와 형식. 운동을 저장하면 서버가 profile.doms 를 써 넣는다. */
    @Test
    void recordsSavedByTheAppAreReadBackWithoutPrivateDetails() throws Exception {
        ReflectionTestUtils.setField(service, "clock", original);
        LocalDate today = LocalDate.now(KST);
        var request = json.readValue("""
            {"goalType":"strength","experienceLevel":"advanced","notes":"NOTE-MARKER","bodyWeightKg":83.7,
             "painAreas":[{"area":"wrist","note":"NOTE-MARKER"}],
             "strengthBaseline":[
               {"exerciseId":"30","exerciseNameSnapshot":"NAME-MARKER","workingWeightKg":77.5,"reps":6}],
             "bodyCompositionSnapshot":[
               {"measuredAt":"%s","bodyWeightKg":80.0,"fatFreeMassKg":60.0},
               {"measuredAt":"%s","bodyWeightKg":84.0,"fatFreeMassKg":61.5},
               {"bodyWeightKg":200.0,"fatFreeMassKg":100.0}]}
            """.formatted(today.minusDays(60), today.minusDays(1)), UserProfileUpdateRequest.class);
        var profile = users.findById(member).orElseThrow();
        profile.updateProfile(request);
        users.saveAndFlush(profile);
        workouts.createWorkoutSession(json.readValue("""
            {"workoutDate":"%s","sessionNote":"NOTE-MARKER","currentPainAreas":["triceps"],"sets":[
              {"exerciseOrder":1,"exerciseId":"30","exerciseNameSnapshot":"NAME-MARKER","setIndex":1,"weightKg":100,
               "reps":6,"rir":1,"rpe":9,"isFailure":true,"restSec":150,"setNote":"NOTE-MARKER"}]}
            """.formatted(today), WorkoutSessionRequest.class));
        assertThat(users.findById(member).orElseThrow().getDoms()).as("Written by the server").hasSize(1);

        Map<String, Object> result = service.current(BENCH);
        assertThat(result).containsEntry("goal", "STRENGTH")
            .containsEntry("baseline", Map.of("weightKg", 77.5, "reps", 6))
            .containsEntry("bodyWeightChangePct", 5.0).containsEntry("relativeStrength", 1.43);
        assertThat(map(result.get("condition"))).as("A wrist loads the forearm, a trigger of this exercise")
            .containsEntry("fatigued", false).containsEntry("pain", true).containsEntry("leanMassChangePct", 2.5);
        assertThat(maps(maps(result.get("history")).getFirst().get("sets")).getFirst()).isEqualTo(Map.of("kg", 100.0,
            "reps", 6, "rir", 1.0, "rpe", 9.0, "failure", true, "pain", true, "poorForm", false, "warmup", false));
        assertThat(json.writeValueAsString(result))
            .doesNotContain("MARKER", member, "83.7", "84.0", "61.5", "wrist", "triceps");
    }

    @Test
    void bodyChangesNeedTwoDatedMeasurementsOfTheSameKind() {
        profile(member, "body_composition_snapshot", """
            [{"measuredAt":"2026-03-10","bodyWeightKg":80,"bodyFatMassKg":20},
             {"measuredAt":"2026-03-16","bodyWeightKg":90},
             {"measuredAt":"2025-12-15","bodyWeightKg":60,"fatFreeMassKg":50},
             {"measuredAt":"broken","bodyWeightKg":50}, {"measuredAt":"2026-02-10","fatFreeMassKg":55}, null]
            """);
        assertThat(service.current(BENCH)).containsEntry("bodyWeightChangePct", null);
        assertThat(condition()).containsEntry("leanMassChangePct", null);

        profile(member, "body_composition_snapshot", """
            [{"measuredAt":"2026-03-10","bodyWeightKg":80,"bodyFatMassKg":20},
             {"measuredAt":"2025-12-16","bodyWeightKg":75,"bodyFatMassKg":15}]
            """);
        assertThat(service.current(BENCH)).containsEntry("bodyWeightChangePct", 6.7);
        assertThat(condition()).as("60 to 60 kg").containsEntry("leanMassChangePct", 0.0);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\u0000', value = {
        "[{\"exercise_id\":30,\"working_weight_kg\":\"60\",\"reps\":\"8\"}] | 60.0",
        "{\"30\":{\"weight_kg\":60,\"reps\":8}} | 60.0",
        "{\"barbell bench press\":{\"weight_kg\":60,\"reps\":8}} | 60.0",
        "[{\"exerciseNameSnapshot\":\"바벨 벤치프레스\",\"workingWeightKg\":60,\"reps\":8}] | 60.0",
        "[{\"exerciseId\":\"30\",\"workingWeightKg\":60,\"reps\":8},"
            + "{\"exerciseNameSnapshot\":\"Barbell Bench Press\",\"workingWeightKg\":99,\"reps\":8}] | 60.0",
        "[{\"exerciseId\":\"31\",\"exerciseNameSnapshot\":\"Barbell Bench Press\",\"workingWeightKg\":60,"
            + "\"reps\":8}] | ",
        "[{\"exerciseId\":\"30\",\"workingWeightKg\":0,\"reps\":8},"
            + "{\"exerciseId\":\"30\",\"workingWeightKg\":501,\"reps\":8}] | ",
        "[{\"exerciseId\":\"30\",\"workingWeightKg\":60,\"reps\":0},null,5,\"text\"] | "})
    void everyStoredBaselineShapeIsReadAndNeverBecomesASession(String stored, Double weight) {
        profile(member, "strength_baseline", stored);
        Map<String, Object> result = service.current(BENCH);
        assertThat(result.get("baseline")).isEqualTo(weight == null ? null : Map.of("weightKg", weight, "reps", 8));
        assertThat(result).containsEntry("history", List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"my-lift", "030", "999999", "9999999999999999999999", "30 OR 1=1"})
    void anExerciseOutsideTheCatalogUsesOnlyItsOwnExactId(String exerciseId) {
        String session = session(member, TODAY, "[\"chest\"]");
        set(session, BENCH, 1, 80, 5);
        assertThat(service.current(exerciseId)).containsEntry("history", List.of()).containsEntry("movement", null)
            .containsEntry("kind", "OTHER").containsEntry("unit", null);
        set(session, exerciseId, 2, 33, 5);
        assertThat(maps(service.current(exerciseId).get("recent"))).singleElement().satisfies(set ->
            assertThat(set).containsEntry("weightKg", 33.0));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void aMissingExerciseIsRefused(String exerciseId) {
        assertThatThrownBy(() -> service.current(exerciseId)).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT_VALUE));
        assertThatThrownBy(() -> service.current("9".repeat(129))).isInstanceOf(BusinessException.class);
    }

    @Test
    void aFailedReadIsAnErrorAndNotAnEmptyHistory() {
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> service.current(BENCH)).isInstanceOf(IllegalStateException.class);
        as(member);
        profile(member, "pain_areas", "[{PRIVATE-MARKER");
        assertThatThrownBy(() -> service.current(BENCH)).isInstanceOf(IllegalStateException.class).hasNoCause()
            .hasMessageNotContaining("MARKER");
        profile(member, "pain_areas", null);
        jdbc.execute("ALTER TABLE workout_sets RENAME TO unavailable_for_test");
        try {
            assertThatThrownBy(() -> service.current(BENCH)).isInstanceOf(DataAccessException.class);
        } finally {
            jdbc.execute("ALTER TABLE unavailable_for_test RENAME TO workout_sets");
        }
    }
}
