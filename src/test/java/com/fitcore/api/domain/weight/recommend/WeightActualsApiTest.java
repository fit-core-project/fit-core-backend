package com.fitcore.api.domain.weight.recommend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.domain.weight.feedback.WeightFeedbackService;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 추천의 실제 결과가 다음 추천에 반영되는지 실제 보안 필터 체인, Flyway, H2, 엔진으로 확인한다. 모든 값은 합성이다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class WeightActualsApiTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 카탈로그의 바벨 벤치프레스. 근비대 목표면 6~12회, 여유 1~3회다. */
    private static final String BENCH = "30";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private WeightFeedbackService feedback;

    private final ObjectMapper json = new ObjectMapper();

    private record Member(String id, String token) {
    }

    private Member member;
    private String machine;
    private String otherMachine;

    @BeforeEach
    void signUp() {
        member = newMember();
        machine = newMachine(member);
        otherMachine = newMachine(member);
    }

    // ---------------------------------------------------------------- V33

    @Test
    void theReportedConditionIsStoredAsGivenAndAnUnknownOneStaysNull() throws Exception {
        JsonNode first = recommend(member, machine, "\"readiness\":\"low\",\"sleepHours\":6.5");
        JsonNode second = recommend(member, machine, "\"readiness\":null");

        Map<String, Object> stored = row(first);
        assertThat(stored.get("sleep_hours").toString()).isEqualTo("6.50");
        assertThat(stored).containsEntry("readiness", "LOW");
        // 앞선 값으로 계산하더라도 회원이 이번에 적지 않은 값을 적은 것처럼 남기지 않는다.
        assertThat(row(second)).containsEntry("sleep_hours", null).containsEntry("readiness", null);
    }

    @Test
    void theStoredConditionIsNotReturnedToTheMemberOrTheTrainerBridge() throws Exception {
        String id = recommend(member, machine, "\"readiness\":\"LOW\",\"sleepHours\":3.25")
            .get("recommendationId").asText();
        send(member, "/api/weight/feedback", "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\"}");

        String mine = mockMvc.perform(get("/api/weight/feedback").header(JwtFilter.AUTHORIZATION_HEADER,
            "Bearer " + member.token())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(mine).contains(id).doesNotContain("sleep", "readiness", "3.25");
        assertThat(feedback.forMember(member.id())).singleElement()
            .satisfies(item -> assertThat(item).doesNotContainKeys("sleepHours", "readiness"));
    }

    // ---------------------------------------------------------------- 장비와 근거

    @Test
    void actualLoadsCountOnlyOnTheMachineTheyWereDoneOn() throws Exception {
        for (int daysAgo : List.of(9, 6, 3)) {
            actual(member, machine, daysAgo, 60.0, 10, null);
        }

        JsonNode same = recommend(member, machine, null);
        assertThat(same.get("weightKg").asDouble()).isEqualTo(60);
        assertThat(same.get("confidence").asText()).isEqualTo("HIGH");
        assertThat(same.get("recent")).hasSize(3);

        JsonNode other = recommend(member, otherMachine, null);
        assertThat(other.get("weightKg").isNull()).isTrue();
        assertThat(reasons(other)).contains("NO_HISTORY");
        assertThat(other.get("recent")).isEmpty();
    }

    @Test
    void onlyResultsOnTheSameKnownMachineCanSupplyPerHandLoads() throws Exception {
        jdbc.update("UPDATE weight_equipment SET unit = 'PER_HAND_KG' WHERE equipment_id = ?", machine);
        for (int daysAgo : List.of(9, 6, 3)) {
            actual(member, machine, daysAgo, 15.0, 10, null);
        }
        JsonNode result = recommend(member, machine, null);
        assertThat(result.required("unit").asText()).isEqualTo("PER_HAND_KG");
        assertThat(result.required("weightKg").asDouble()).isEqualTo(15);
        assertThat(result.required("recent")).hasSize(3);
        assertThat(recommend(member, otherMachine, null).required("weightKg").isNull()).isTrue();
        JsonNode unselected = recommend(member, null, null);
        assertThat(unselected.required("weightKg").isNull()).isTrue();
        assertThat(unselected.required("recent")).isEmpty();
        jdbc.update("DELETE FROM weight_equipment WHERE equipment_id = ?", machine);
        JsonNode removed = recommend(member, null, null);
        assertThat(removed.required("weightKg").isNull()).isTrue();
        assertThat(removed.required("recent")).isEmpty();
    }
    @Test
    void anotherMembersActualsAreNeverRead() throws Exception {
        Member stranger = newMember();
        actual(stranger, null, 3, 60.0, 10, null);
        actual(stranger, null, 0, 60.0, 10, "pain = 1");
        send(stranger, "/api/weight/recommend", "{\"exerciseId\":\"30\",\"sleepHours\":2,\"readiness\":\"LOW\"}");

        JsonNode mine = recommend(member, null, null);

        assertThat(mine.get("weightKg").isNull()).isTrue();
        assertThat(mine.get("blocked").asBoolean()).isFalse();
        assertThat(mine.get("recent")).isEmpty();
        assertThat(reasons(mine)).contains("NO_HISTORY").doesNotContain("FATIGUED", "LOW_READINESS", "PAIN");
    }

    @Test
    void acceptingWithoutTheActualWeightIsNotEvidence() throws Exception {
        actual(member, machine, 6, null, null, null);
        actual(member, machine, 3, null, 12, null);

        JsonNode answer = recommend(member, machine, null);

        assertThat(answer.get("weightKg").isNull()).isTrue();
        assertThat(reasons(answer)).contains("NO_HISTORY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"WARMUP", "DROP", "ASSISTED", "FORCED"})
    void setsThatAreNotWorkingSetsAreNeitherLoadNorFailure(String type) throws Exception {
        actual(member, machine, 6, 60.0, 10, null);
        actual(member, machine, 3, 100.0, 12, "failed = 1, form_issue = 1, set_type = '" + type + "'");

        JsonNode answer = recommend(member, machine, null);

        assertThat(answer.get("weightKg").asDouble()).isEqualTo(60);
        assertThat(reasons(answer)).doesNotContain("RECENT_FAILURE", "POOR_FORM");
        assertThat(answer.get("recent")).hasSize(1);
    }

    @Test
    void aSetInBothTheWorkoutAndTheActualsIsOneSessionOfThatDay() throws Exception {
        workout(member, 3, 60, 12);
        actual(member, null, 3, 60.0, 12, null);

        JsonNode once = recommend(member, machine, null);
        assertThat(once.get("weightKg").asDouble()).isEqualTo(60);
        assertThat(reasons(once)).contains("CEILING_NOT_REACHED_TWICE").doesNotContain("TWO_SESSIONS_AT_CEILING");
        assertThat(once.get("recent")).hasSize(1);

        actual(member, null, 6, 60.0, 12, null);
        JsonNode twice = recommend(member, machine, null);
        assertThat(twice.get("weightKg").asDouble()).isEqualTo(62.5);
        assertThat(reasons(twice)).contains("TWO_SESSIONS_AT_CEILING");
    }

    @Test
    void aWorkoutIsTiedToAMachineOnlyWhenEverySetMatches() throws Exception {
        String session = workout(member, 3, 60, 10);
        set(session, 2, 60, 9);
        actual(member, machine, 3, 60.0, 10, null);
        assertThat(recommend(member, otherMachine, null).get("weightKg").asDouble()).isEqualTo(60);

        actual(member, machine, 3, 60.0, 9, null);
        assertThat(recommend(member, otherMachine, null).get("weightKg").isNull()).isTrue();
        assertThat(recommend(member, machine, null).get("weightKg").asDouble()).isEqualTo(60);
    }

    // ---------------------------------------------------------------- 통증, 실패, 자세

    @ParameterizedTest
    @ValueSource(strings = {"pain = 1", "stop_reason = '어깨가 아파서'", "pain = 0, stop_reason = 'Shoulder pain'",
        "pain = 1, set_type = 'WARMUP'"})
    void painEarlierTodayStopsTheExerciseOnEveryMachine(String flags) throws Exception {
        actual(member, machine, 3, 60.0, 10, null);
        actual(member, machine, 0, 60.0, 8, flags);

        for (String current : new String[] {machine, otherMachine, null}) {
            JsonNode answer = recommend(member, current, null);
            assertThat(answer.get("weightKg").isNull()).isTrue();
            assertThat(answer.get("blocked").asBoolean()).isTrue();
            assertThat(reasons(answer)).contains("PAIN");
        }
    }

    @Test
    void painAtALightWeightKeepsTheNextOneBelowItDespiteHeavierHistory() throws Exception {
        for (int daysAgo : List.of(16, 12, 9)) {
            actual(member, machine, daysAgo, 60.0, 10, null);
        }
        actual(member, machine, 2, 50.0, 10, "pain = 1");

        JsonNode answer = recommend(member, machine, null);

        assertThat(answer.get("weightKg").asDouble()).isPositive().isLessThan(50);
        assertThat(reasons(answer)).contains("RECENT_PAIN");
    }

    /** 운동 기록에 통증을 적지 않은 것은 통증이 없었다는 뜻이 아니다. */
    @Test
    void painStaysOpenUntilItIsReportedGoneOrAWeekPasses() throws Exception {
        actual(member, machine, 3, 60.0, 10, "pain = 1");
        actual(member, machine, 2, 60.0, 10, null);
        assertThat(recommend(member, machine, null).get("weightKg").asDouble()).isLessThan(60);

        actual(member, machine, 1, 60.0, 10, "pain = 0");
        JsonNode relieved = recommend(member, machine, null);
        assertThat(relieved.get("weightKg").asDouble()).isEqualTo(60);
        assertThat(reasons(relieved)).doesNotContain("RECENT_PAIN");

        Member later = newMember();
        actual(later, null, 9, 60.0, 10, "pain = 1");
        actual(later, null, 2, 60.0, 10, null);
        JsonNode old = recommend(later, null, null);
        assertThat(old.get("weightKg").asDouble()).isEqualTo(60);
        assertThat(old.get("blocked").asBoolean()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"50,8,form_issue = 1,POOR_FORM", "50,8,stop_reason = '자세가 무너짐',POOR_FORM",
        "50,3,failed = 1,RECENT_FAILURE", "62.5,0,failed = 1,RECENT_FAILURE"})
    void aFailedOrPoorSetIsNeverFollowedByAHeavierOne(double kg, int reps, String flags, String reason)
        throws Exception {
        for (int daysAgo : List.of(9, 6)) {
            actual(member, machine, daysAgo, 60.0, 12, null);
        }
        actual(member, machine, 2, kg, reps, flags);

        JsonNode answer = recommend(member, machine, null);

        assertThat(answer.get("weightKg").asDouble()).isPositive().isLessThanOrEqualTo(Math.min(kg, 60));
        assertThat(reasons(answer)).contains(reason).doesNotContain("TWO_SESSIONS_AT_CEILING");
    }

    @Test
    void aWeightThatDidNotMoveAtAllIsNotSuggestedAgain() throws Exception {
        actual(member, machine, 6, 60.0, 12, null);
        actual(member, machine, 2, 60.0, 0, "failed = 1");

        assertThat(recommend(member, machine, null).get("weightKg").isNull()).isTrue();
    }

    /** 앱은 방금 한 세트를 previousSets 로도 보내고 결과로도 남긴다. */
    @Test
    void aHardSetTodayLowersTheNextOneAndIsCountedOnce() throws Exception {
        actual(member, machine, 6, 60.0, 10, null);
        actual(member, machine, 3, 60.0, 10, null);
        String sent = "\"previousSets\":[{\"weightKg\":60,\"reps\":5,\"failed\":true}]";
        double expected = recommend(member, machine, sent).get("weightKg").asDouble();
        assertThat(expected).isLessThan(60);

        actual(member, machine, 0, 60.0, 5, "failed = 1");

        assertThat(recommend(member, machine, null).get("weightKg").asDouble()).isEqualTo(expected);
        assertThat(recommend(member, machine, sent).get("weightKg").asDouble()).isEqualTo(expected);
        // 요청이 실패를 빠뜨려도 결과에 적은 실패를 잃지 않는다.
        assertThat(recommend(member, machine, "\"previousSets\":[{\"weightKg\":60,\"reps\":5}]").get("weightKg")
            .asDouble()).isEqualTo(expected);
        actual(member, machine, 0, 55.0, 0, "failed = 1");
        assertThat(reasons(recommend(member, machine, null))).contains("FAILED_SET");
    }

    // ---------------------------------------------------------------- 컨디션

    @Test
    void sleepAndReadinessReportedEarlierTodayStillCountButNotTomorrow() throws Exception {
        for (int daysAgo : List.of(6, 3)) {
            actual(member, machine, daysAgo, 60.0, 10, null);
        }
        String first = recommend(member, machine, "\"sleepHours\":4,\"readiness\":\"LOW\"")
            .get("recommendationId").asText();

        JsonNode later = recommend(member, machine, null);
        assertThat(reasons(later)).contains("FATIGUED", "LOW_READINESS");
        assertThat(later.get("weightKg").asDouble()).isLessThan(60);

        // 이번 요청에 적은 값이 먼저다.
        assertThat(reasons(recommend(member, machine, "\"sleepHours\":8,\"readiness\":\"NORMAL\"")))
            .doesNotContain("FATIGUED", "LOW_READINESS");

        jdbc.update("DELETE FROM weight_recommendations WHERE user_id = ? AND readiness = 'NORMAL'", member.id());
        jdbc.update("UPDATE weight_recommendations SET created_at = ? WHERE recommendation_id = ?", noon(1), first);
        JsonNode nextDay = recommend(member, machine, null);
        assertThat(reasons(nextDay)).doesNotContain("FATIGUED", "LOW_READINESS");
        assertThat(nextDay.get("weightKg").asDouble()).isEqualTo(60);
    }

    @Test
    void privateValuesAreNotLogged(CapturedOutput output) throws Exception {
        int start = output.getAll().length();
        actual(member, machine, 0, 61.25, 7, "pain = 1, stop_reason = 'PRIVATE-MARKER 통증'");
        recommend(member, machine, "\"sleepHours\":3.75,\"readiness\":\"LOW\"");
        // Ignore only the logger timestamp prefix. A time such as 15:49:13.758 contains the sleep value 3.75.
        String logs = output.getAll().substring(start)
            .replaceAll("(?m)^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d+", "");
        assertThat(logs).doesNotContain("PRIVATE-MARKER").doesNotContain("61.25").doesNotContain("3.75")
            .doesNotContain(member.id());
    }

    // ---------------------------------------------------------------- helpers

    private JsonNode recommend(Member who, String equipmentId, String fields) throws Exception {
        return send(who, "/api/weight/recommend", "{\"exerciseId\":\"" + BENCH + "\""
            + (equipmentId == null ? "" : ",\"equipmentId\":\"" + equipmentId + "\"")
            + (fields == null ? "" : "," + fields) + "}");
    }

    private JsonNode send(Member who, String path, String body) throws Exception {
        return json.readTree(mockMvc.perform(post(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + who.token())
            .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray());
    }

    private static List<String> reasons(JsonNode answer) {
        return StreamSupport.stream(answer.get("reasons").spliterator(), false).map(JsonNode::asText).toList();
    }

    private Map<String, Object> row(JsonNode answer) {
        return jdbc.queryForMap("SELECT sleep_hours, readiness FROM weight_recommendations"
            + " WHERE recommendation_id = ?", answer.get("recommendationId").asText());
    }

    /** 추천 60kg 을 받아들였다고 적고, 실제 값은 주어진 것만 적는다. */
    private void actual(Member who, String equipmentId, int daysAgo, Double kg, Integer reps, String flags) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO weight_recommendations (recommendation_id, user_id, exercise_id, equipment_id,"
            + " weight_kg, min_reps, max_reps, exploration, blocked, engine_version, created_at)"
            + " VALUES (?, ?, ?, ?, 60, 6, 12, 0, 0, 'weight-1', ?)", id, who.id(), BENCH, equipmentId, noon(daysAgo));
        jdbc.update("INSERT INTO weight_feedback (recommendation_id, decision, actual_weight_kg, actual_reps,"
            + " actual_rir, recorded_at) VALUES (?, 'ACCEPTED', ?, ?, ?, ?)", id, kg, reps, reps == null ? null : 2, noon(daysAgo));
        if (flags != null) {
            jdbc.update("UPDATE weight_feedback SET " + flags + " WHERE recommendation_id = ?", id);
        }
    }

    private String workout(Member who, int daysAgo, double kg, int reps) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date) VALUES (?, ?, ?)",
            id, who.id(), LocalDate.now(KST).minusDays(daysAgo));
        set(id, 1, kg, reps);
        return id;
    }

    private void set(String session, int index, double kg, int reps) {
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, weight_kg, reps, rir, rest_sec)"
            + " VALUES (?, ?, 1, ?, 'x', ?, ?, ?, 2, 120)",
            UUID.randomUUID().toString(), session, BENCH, index, kg, reps);
    }

    private static LocalDateTime noon(int daysAgo) {
        return LocalDate.now(KST).minusDays(daysAgo).atTime(12, 0).atZone(KST)
            .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private String newMachine(Member who) {
        String id = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO weight_equipment (equipment_id, user_id, gym_name, machine_alias, exercise_id,"
            + " unit_kg, weights_kg, unit, created_at, updated_at) VALUES (?, ?, 'gym', 'bench', ?, 2.5, '', 'KG', ?, ?)",
            id, who.id(), BENCH, now, now);
        return id;
    }

    private Member newMember() {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        jdbc.update("UPDATE user_profiles SET goal_type = 'hypertrophy', experience_level = 'intermediate'"
            + " WHERE user_id = ?", user.getUserId());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), "synthetic-" + UUID.randomUUID());
        PrincipalDetails principal = new PrincipalDetails(user, Map.of(), socialAccountId);
        return new Member(user.getUserId(), tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null));
    }
}
