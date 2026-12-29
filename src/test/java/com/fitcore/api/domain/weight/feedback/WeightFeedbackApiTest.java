package com.fitcore.api.domain.weight.feedback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 실제 보안 필터 체인, Flyway, H2 로 확인한다. 모든 식별자는 합성 값이다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties =
    "spring.datasource.url=jdbc:h2:mem:weight-feedback-${random.uuid};DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL;LOCK_TIMEOUT=20000")
class WeightFeedbackApiTest {
    private static final String FEEDBACK = "/api/weight/feedback";
    private static final String CONSENT = "/api/weight/analytics-consent";
    private static final String ANALYTICS = "/api/weight/analytics";
    private static final String NOTHING = "{\"count\":0,\"adopted\":0,\"modified\":0,\"rejected\":0,\"targetMet\":0,"
        + "\"tooLight\":0,\"tooHeavy\":0,\"failures\":0,\"meanAbsoluteErrorKg\":null,\"byEquipment\":[]}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private WeightFeedbackService service;
    @Autowired
    private WeightAnalyticsService analytics;
    @Autowired
    private WithdrawnUserDataPurger purger;

    private final ObjectMapper json = new ObjectMapper();

    private record Login(String userId, PrincipalDetails principal, String token) {
    }

    // ---------------------------------------------------------------- 추천 저장

    @Test
    void recommendationIsStoredForTheCurrentUserWithoutHistoryOrReasons() {
        Login login = newLogin();
        Map<String, Object> input = recommendation("62.504", "machine-1");
        input.put("recommendationId", "chosen-by-caller");
        input.put("reasons", List.of("RECENT_PAIN"));
        input.put("recent", List.of(Map.of("date", "2026-12-28", "weightKg", 60)));

        String id = record(login, input);

        assertThat(UUID.fromString(id)).isNotNull();
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT * FROM weight_recommendations WHERE recommendation_id = ?", id);
        assertThat(row).containsEntry("user_id", login.userId()).containsEntry("exercise_id", "101")
            .containsEntry("equipment_id", "machine-1").containsEntry("set_index", 2)
            .containsEntry("min_reps", 8).containsEntry("max_reps", 12)
            .containsEntry("confidence", "HIGH").containsEntry("engine_version", "weight-1");
        assertThat(row.get("weight_kg").toString()).isEqualTo("62.50");
        assertThat(row.toString()).doesNotContain("RECENT_PAIN").doesNotContain("2026-12-28");
    }

    @Test
    void recommendationWithoutAWeightOrOptionalValuesIsStored() throws Exception {
        Login login = newLogin();
        String id = record(login, Map.of("exerciseId", "101", "version", 3, "blocked", true));

        submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"REJECTED\"}").andExpect(status().isOk())
            .andExpect(jsonPath("$.recommendedWeightKg").isEmpty());
    }

    @Test
    void incompleteOrImpossibleRecommendationsAreRefused() {
        Login login = newLogin();
        for (String missing : List.of("exerciseId", "version")) {
            Map<String, Object> input = recommendation("60", null);
            input.remove(missing);
            assertThatThrownBy(() -> record(login, input)).isInstanceOf(DataIntegrityViolationException.class);
        }
        for (Map.Entry<String, Object> wrong : Map.<String, Object>of(
            "weightKg", -1, "setIndex", 0, "maxReps", 7, "confidence", "S").entrySet()) {
            Map<String, Object> input = recommendation("60", null);
            input.put(wrong.getKey(), wrong.getValue());
            assertThatThrownBy(() -> record(login, input)).as(wrong.getKey())
                .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM weight_recommendations WHERE user_id = ?",
            Integer.class, login.userId())).isZero();
    }

    // ---------------------------------------------------------------- 결과 기록

    @Test
    void responseHasExactlyTheContractFields() throws Exception {
        Login login = newLogin();
        String id = record(login, recommendation("60", null));

        JsonNode body = body(submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"MODIFIED\","
            + "\"actualWeightKg\":57.5,\"actualReps\":10,\"actualRir\":1.5,\"failed\":false,\"formIssue\":false,"
            + "\"pain\":true,\"reason\":\" 어깨가 불편함 \",\"setType\":\"WORKING\",\"restSeconds\":120,"
            + "\"stopReason\":\"시간 부족\"}").andExpect(status().isOk()));

        assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder("recommendationId", "decision",
            "actualWeightKg", "actualReps", "actualRir", "failed", "formIssue", "pain", "reason", "setType",
            "restSeconds", "stopReason", "exerciseId", "recommendedWeightKg", "recordedAt");
        assertThat(body.get("exerciseId").asText()).isEqualTo("101");
        assertThat(body.get("recommendedWeightKg").isNumber()).isTrue();
        assertThat(body.get("recommendedWeightKg").asDouble()).isEqualTo(60);
        assertThat(body.get("actualWeightKg").asDouble()).isEqualTo(57.5);
        assertThat(body.get("actualReps").asInt()).isEqualTo(10);
        assertThat(body.get("actualRir").asDouble()).isEqualTo(1.5);
        assertThat(body.get("failed").isBoolean()).isTrue();
        assertThat(body.get("pain").asBoolean()).isTrue();
        assertThat(body.get("reason").asText()).isEqualTo("어깨가 불편함");
        assertThat(body.get("restSeconds").asInt()).isEqualTo(120);
        assertThat(Instant.parse(body.get("recordedAt").asText()))
            .isBetween(Instant.now().minusSeconds(60), Instant.now().plusSeconds(1));
        assertThat(body(read(login, FEEDBACK))).containsExactly(body);
    }

    @Test
    void decisionFirstActualsLaterAndRetriesKeepOneResult() throws Exception {
        Login login = newLogin();
        String id = record(login, recommendation("60", null));
        String decision = "{\"recommendationId\":\"" + id + "\",\"decision\":\"MODIFIED\",\"reason\":\"가볍게\"}";
        String actual = "{\"recommendationId\":\"" + id + "\",\"decision\":\"MODIFIED\",\"actualWeightKg\":55,"
            + "\"actualReps\":0,\"failed\":true}";

        JsonNode first = body(submit(login, decision).andExpect(status().isOk()));
        assertThat(first.get("actualReps").isNull()).isTrue();
        assertThat(first.get("failed").isNull()).isTrue();
        JsonNode second = body(submit(login, actual).andExpect(status().isOk()));
        assertThat(second.get("actualReps").asInt()).isZero();
        assertThat(second.get("reason").asText()).isEqualTo("가볍게");
        assertThat(second.get("recordedAt")).isEqualTo(first.get("recordedAt"));

        assertThat(body(submit(login, actual))).isEqualTo(second);
        // 늦게 다시 도착한 첫 요청이 실제 값을 지우지 않는다.
        assertThat(body(submit(login, decision))).isEqualTo(second);
        assertThat(body(submit(login, second.toString()))).isEqualTo(second);
        assertThat(body(submit(login, "{\"recommendationId\":\"" + id
            + "\",\"decision\":\"MODIFIED\",\"reason\":\"\"}")).get("reason").isNull()).isTrue();
        assertThat(results(id)).isEqualTo(1);
    }

    @Test
    void concurrentRequestsForOneRecommendationLeaveOneMergedResult() throws Exception {
        Login login = newLogin();
        String id = record(login, recommendation("60", null));
        List<String> parts = List.of("\"actualWeightKg\":60", "\"actualReps\":9", "\"actualRir\":1", "\"failed\":false",
            "\"pain\":false", "\"reason\":\"r\"", "\"restSeconds\":90", "\"stopReason\":\"s\"");
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> pending = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(parts.size())) {
            for (String part : parts) {
                pending.add(pool.submit(() -> {
                    start.await();
                    return submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\"," + part + "}")
                        .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> response : pending) {
                assertThat(response.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }
        JsonNode merged = body(read(login, FEEDBACK));
        assertThat(merged).hasSize(1);
        for (String part : parts) {
            assertThat(merged.get(0).get(part.substring(1, part.indexOf('"', 1))).isNull()).as(part).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"decision\":null", "\"decision\":\"accepted\"", "\"decision\":0", "\"decision\":\"MAYBE\"",
        "\"decision\":\"ACCEPTED\",\"actualWeightKg\":-0.5", "\"decision\":\"ACCEPTED\",\"actualWeightKg\":500.5",
        "\"decision\":\"ACCEPTED\",\"actualWeightKg\":1e-999999999", "\"decision\":\"ACCEPTED\",\"actualWeightKg\":\"x\"",
        "\"decision\":\"ACCEPTED\",\"actualReps\":-1", "\"decision\":\"ACCEPTED\",\"actualReps\":51",
        "\"decision\":\"ACCEPTED\",\"actualReps\":1.5", "\"decision\":\"ACCEPTED\",\"actualRir\":10.5",
        "\"decision\":\"ACCEPTED\",\"setType\":\"working\"", "\"decision\":\"ACCEPTED\",\"restSeconds\":3601"
    })
    void invalidValuesAreBadRequests(String fields) throws Exception {
        Login login = newLogin();
        String id = record(login, recommendation("60", null));

        submit(login, "{\"recommendationId\":\"" + id + "\"," + fields + "}").andExpect(status().isBadRequest());
        assertThat(results(id)).isZero();
    }

    @Test
    void missingBodyIdOrTooLongReasonIsABadRequest() throws Exception {
        Login login = newLogin();
        String id = record(login, recommendation("60", null));

        submit(login, "").andExpect(status().isBadRequest());
        submit(login, "{\"decision\":\"ACCEPTED\"}").andExpect(status().isBadRequest());
        submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\",\"reason\":\""
            + "가".repeat(1001) + "\"}").andExpect(status().isBadRequest());
        submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\",\"reason\":\""
            + "가".repeat(1000) + "\"}").andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void anonymousRequestsAreUnauthorized() throws Exception {
        for (MockHttpServletRequestBuilder request : List.of(get(FEEDBACK), get(CONSENT), get(ANALYTICS),
            post(FEEDBACK).contentType(MediaType.APPLICATION_JSON).content("{}"),
            put(CONSENT).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))) {
            mockMvc.perform(request).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void anotherUsersRecommendationLooksLikeAnUnknownOne() throws Exception {
        Login owner = newLogin();
        Login other = newLogin();
        String id = record(owner, recommendation("60", null));

        JsonNode foreign = body(submit(other, accepted(id)).andExpect(status().isNotFound()));
        JsonNode unknown = body(submit(other, accepted(UUID.randomUUID().toString())).andExpect(status().isNotFound()));
        assertThat(foreign.get("code")).isEqualTo(unknown.get("code"));
        assertThat(foreign.get("message")).isEqualTo(unknown.get("message"));
        assertThat(results(id)).isZero();

        submit(owner, accepted(id)).andExpect(status().isOk());
        submit(other, "{\"recommendationId\":\"" + id + "\",\"decision\":\"REJECTED\"}").andExpect(status().isNotFound());
        assertThat(body(read(owner, FEEDBACK)).get(0).get("decision").asText()).isEqualTo("ACCEPTED");
        read(other, FEEDBACK).andExpect(content().json("[]", JsonCompareMode.STRICT));
    }

    @Test
    void aDecisionBeforeTrainingDoesNotBackdateTheFirstActualSetOrMoveItOnRetry() throws Exception {
        Login login = newLogin();
        String id = record(login, recommendation("60", null));
        submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\"}").andExpect(status().isOk());
        jdbc.update("UPDATE weight_feedback SET recorded_at='2000-01-01 00:00:00' WHERE recommendation_id=?", id);
        String result = "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\",\"actualReps\":8}";
        JsonNode first = body(submit(login, result).andExpect(status().isOk()));
        assertThat(first.required("recordedAt").asText()).doesNotStartWith("2000");
        jdbc.update("UPDATE weight_feedback SET recorded_at='2001-01-01 00:00:00' WHERE recommendation_id=?", id);
        JsonNode retry = body(submit(login, result).andExpect(status().isOk()));
        assertThat(retry.required("recordedAt").asText()).startsWith("2001");
    }
    @Test
    void fieldsTheServerOwnsAreIgnoredInRequests() throws Exception {
        Login login = newLogin();
        Login other = newLogin();
        String id = record(login, recommendation("60", null));

        JsonNode body = body(mockMvc.perform(bearer(post(FEEDBACK), login).param("userId", other.userId())
            .contentType(MediaType.APPLICATION_JSON).content("{\"recommendationId\":\"" + id
                + "\",\"decision\":\"ACCEPTED\",\"userId\":\"" + other.userId() + "\",\"exerciseId\":\"999\","
                + "\"recommendedWeightKg\":1,\"recordedAt\":\"2000-01-01T00:00:00Z\"}")).andExpect(status().isOk()));

        assertThat(body.get("exerciseId").asText()).isEqualTo("101");
        assertThat(body.get("recommendedWeightKg").asDouble()).isEqualTo(60);
        assertThat(body.get("recordedAt").asText()).doesNotStartWith("2000");
        assertThat(body(mockMvc.perform(bearer(get(FEEDBACK), other).param("userId", login.userId())))).isEmpty();
    }

    @Test
    void listIsTheNewestHundredAndTheTrainerBridgeSeesTheSameItems() throws Exception {
        Login login = newLogin();
        LocalDateTime start = LocalDateTime.of(2026, 12, 1, 0, 0);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            ids.add(result(login.userId(), "v", start.plusMinutes(i), "ACCEPTED", null, 10));
        }

        JsonNode mine = body(read(login, FEEDBACK).andExpect(status().isOk()));

        assertThat(mine).hasSize(100);
        assertThat(mine.get(0).get("recommendationId").asText()).isEqualTo(ids.get(100));
        assertThat(mine.get(99).get("recommendationId").asText()).isEqualTo(ids.get(1));
        assertThat(json.readTree(json.writeValueAsString(service.forMember(login.userId())))).isEqualTo(mine);
        assertThat(service.forMember(newLogin().userId())).isEmpty();
    }

    // ---------------------------------------------------------------- 동의와 분석

    @Test
    void analyticsNeedConsentAndStopAsSoonAsItIsWithdrawn() throws Exception {
        Login login = newLogin();
        submit(login, accepted(record(login, recommendation("60", "machine-1")))).andExpect(status().isOk());

        read(login, CONSENT).andExpect(content().json("{\"enabled\":false}", JsonCompareMode.STRICT));
        read(login, ANALYTICS).andExpect(status().isOk()).andExpect(content().json(NOTHING, JsonCompareMode.STRICT));

        consent(login, "true").andExpect(status().isOk())
            .andExpect(content().json("{\"enabled\":true}", JsonCompareMode.STRICT));
        read(login, CONSENT).andExpect(content().json("{\"enabled\":true}", JsonCompareMode.STRICT));
        read(login, ANALYTICS).andExpect(jsonPath("$.count").value(1));

        consent(login, "false").andExpect(content().json("{\"enabled\":false}", JsonCompareMode.STRICT));
        read(login, ANALYTICS).andExpect(content().json(NOTHING, JsonCompareMode.STRICT));
        // 동의와 관계없이 기록 자체는 계속 쓸 수 있다.
        submit(login, accepted(record(login, recommendation("60", null)))).andExpect(status().isOk());
        assertThat(body(read(login, FEEDBACK))).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "1", "null", "[true]", "{}"})
    void onlyAnExplicitJsonBooleanChangesConsent(String value) throws Exception {
        Login login = newLogin();
        consent(login, value).andExpect(status().isBadRequest());
        read(login, CONSENT).andExpect(jsonPath("$.enabled").value(false));

        consent(login, "true").andExpect(status().isOk());
        consent(login, value).andExpect(status().isBadRequest());
        read(login, CONSENT).andExpect(jsonPath("$.enabled").value(true));
    }

    @Test
    void consentStartTimeOnlyMovesWhenTheStateChanges() throws Exception {
        Login login = newLogin();
        LocalDateTime old = LocalDateTime.of(2026, 1, 1, 0, 0);
        consent(login, "true").andExpect(status().isOk());
        jdbc.update("UPDATE weight_analytics_consents SET changed_at = ? WHERE user_id = ?", old, login.userId());

        consent(login, "true").andExpect(status().isOk());
        assertThat(consentStart(login)).isEqualTo(old);
        consent(login, "false").andExpect(status().isOk());
        consent(login, "true").andExpect(status().isOk());
        assertThat(consentStart(login)).isAfter(old);
    }

    @Test
    void consentEndsWhenTheAccountAccessChanges() throws Exception {
        Login login = newLogin();
        consent(login, "true").andExpect(status().isOk());
        jdbc.update("UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?", login.userId());

        assertThat(analytics.consented(login.userId())).isFalse();
        assertThat(analytics.summary(login.userId())).isEqualTo(WeightAnalytics.EMPTY);
        assertThat(analytics.changeConsent(login.userId(), true)).isTrue();
    }

    @Test
    void analyticsJudgeOnlyWhatTheResultsShow() throws Exception {
        Login login = newLogin();
        consent(login, "true").andExpect(status().isOk());
        // 추천은 60kg, 8~12회다.
        send(login, "m1", "ACCEPTED", "\"actualWeightKg\":60,\"actualReps\":8");                 // 목표 달성
        send(login, "m1", "ACCEPTED", "\"actualReps\":13");                                      // 과소
        send(login, "m2", "ACCEPTED", "\"actualWeightKg\":60,\"actualReps\":7,\"failed\":true"); // 과대, 실패
        send(login, "m2", "MODIFIED", "\"actualWeightKg\":55,\"actualReps\":12");                // 목표 달성, 오차 5
        send(login, "m2", "MODIFIED", "\"actualWeightKg\":50,\"actualReps\":20");                // 오차 10, 과소로 보지 않음
        send(login, null, "REJECTED", "\"reason\":\"싫음\"");
        // 아래는 결정만 세고 정확도와 실패에서는 뺀다.
        for (String setType : List.of("WARMUP", "DROP", "ASSISTED", "FORCED")) {
            send(login, null, "ACCEPTED",
                "\"actualWeightKg\":20,\"actualReps\":10,\"failed\":true,\"setType\":\"" + setType + "\"");
        }
        send(login, null, "ACCEPTED", "\"actualWeightKg\":60,\"actualReps\":3,\"pain\":true");
        send(login, null, "ACCEPTED", "\"actualWeightKg\":60,\"actualReps\":20,\"formIssue\":true");
        Login other = newLogin();
        send(other, "m1", "ACCEPTED", "\"actualWeightKg\":10,\"actualReps\":10");

        // 오차는 중량을 기록한 0, 0, 5, 10 의 평균이다.
        read(login, ANALYTICS).andExpect(status().isOk()).andExpect(content().json("{\"count\":12,\"adopted\":9,"
            + "\"modified\":2,\"rejected\":1,\"targetMet\":2,\"tooLight\":1,\"tooHeavy\":1,\"failures\":1,"
            + "\"meanAbsoluteErrorKg\":3.75,\"byEquipment\":["
            + "{\"equipmentId\":\"m2\",\"count\":3,\"meanAbsoluteErrorKg\":5.00},"
            + "{\"equipmentId\":\"m1\",\"count\":2,\"meanAbsoluteErrorKg\":0.00}]}", JsonCompareMode.STRICT));
    }

    // ---------------------------------------------------------------- 주간 집계

    @Test
    void weeklyTotalsNeedTenConsentingPeopleAndAreWrittenOnce() {
        LocalDate monday = LocalDate.of(2031, 1, 6);
        LocalDateTime sundayNight = LocalDateTime.of(2031, 1, 5, 14, 59, 59); // KST 일요일 23:59:59
        String version = "weekly-" + UUID.randomUUID();
        List<String> people = consenting(9);
        people.forEach(user -> result(user, version, sundayNight, "ACCEPTED", "60", 10));
        result(people.getFirst(), version, sundayNight, "MODIFIED", "55", 10);

        analytics.aggregateWeeks(monday);
        assertThat(weekly(version)).isEmpty();

        String tenth = consenting(1).getFirst();
        result(tenth, version, sundayNight.minusDays(6), "REJECTED", null, null);
        result(tenth, version, sundayNight.plusSeconds(1), "ACCEPTED", "60", 10); // KST 월요일 00:00
        analytics.aggregateWeeks(monday);
        analytics.aggregateWeeks(monday.plusDays(6));

        List<Map<String, Object>> rows = weekly(version);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = new HashMap<>(rows.getFirst());
        assertThat(row.remove("week_start").toString()).isEqualTo("2030-12-30");
        assertThat(row.remove("mean_absolute_error_kg").toString()).isEqualTo("0.50");
        assertThat(row.remove("engine_version")).isEqualTo(version);
        assertThat(row).isEqualTo(Map.of("result_count", 11L, "adopted", 9L, "modified", 1L, "rejected", 1L,
            "target_met", 10L, "too_light", 0L, "too_heavy", 0L, "failures", 0L));
    }

    @Test
    void weeklyTotalsLeaveOutEveryoneWithoutCurrentConsent() {
        LocalDateTime time = LocalDateTime.of(2032, 1, 7, 3, 0);
        String version = "excluded-" + UUID.randomUUID();
        List<String> people = consenting(10);
        people.forEach(user -> result(user, version, time, "ACCEPTED", "60", 10));
        result(newLogin().userId(), version, time, "REJECTED", null, null);
        for (String change : List.of(
            "UPDATE weight_analytics_consents SET enabled = 0 WHERE user_id = ?",
            "UPDATE weight_analytics_consents SET changed_at = '2032-01-07 03:00:01' WHERE user_id = ?",
            "UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?",
            "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
            "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?",
            "UPDATE user_profiles SET sandbox_owner_id = user_id, sandbox_persona = 'MEMBER_1' WHERE user_id = ?")) {
            String user = consenting(1).getFirst();
            result(user, version, time, "REJECTED", null, null);
            assertThat(jdbc.update(change, user)).as(change).isEqualTo(1);
        }

        // 두 주를 건너뛰어도 채운다.
        analytics.aggregateWeeks(LocalDate.of(2032, 1, 28));

        assertThat(weekly(version)).singleElement().satisfies(row -> assertThat(row)
            .containsEntry("result_count", 10L).containsEntry("adopted", 10L).containsEntry("rejected", 0L));
    }

    @Test
    void weeklyTableHasNoPersonalColumns() {
        assertThat(jdbc.queryForList("SELECT LOWER(column_name) FROM information_schema.columns"
            + " WHERE LOWER(table_name) = 'weight_feedback_weekly'", String.class))
            .containsExactlyInAnyOrder("week_start", "engine_version", "result_count", "adopted", "modified",
                "rejected", "target_met", "too_light", "too_heavy", "failures", "mean_absolute_error_kg");
    }

    // ---------------------------------------------------------------- 탈퇴 정리

    @Test
    void purgingAWithdrawnAccountRemovesOnlyItsOwnRows() {
        String gone = consenting(1).getFirst();
        String kept = consenting(1).getFirst();
        LocalDateTime time = LocalDateTime.of(2026, 12, 1, 0, 0);
        String goneId = result(gone, "v", time, "ACCEPTED", "60", 10);
        String keptId = result(kept, "v", time, "ACCEPTED", "60", 10);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?", time, gone);

        assertThat(purger.purgeUser(gone, time.plusDays(30))).isNotEmpty();

        assertThat(results(goneId)).isZero();
        assertThat(results(keptId)).isEqualTo(1);
        for (String table : List.of("weight_recommendations", "weight_analytics_consents")) {
            assertThat(jdbc.queryForList("SELECT user_id FROM " + table + " WHERE user_id IN (?, ?)",
                String.class, gone, kept)).as(table).containsExactly(kept);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Map<String, Object> recommendation(String weightKg, String equipmentId) {
        Map<String, Object> input = new HashMap<>();
        input.put("exerciseId", "101");
        input.put("equipmentId", equipmentId);
        input.put("setIndex", 2);
        input.put("weightKg", Double.valueOf(weightKg));
        input.put("minReps", 8);
        input.put("maxReps", 12);
        input.put("confidence", "HIGH");
        input.put("exploration", false);
        input.put("blocked", false);
        input.put("version", "weight-1");
        return input;
    }

    private static String accepted(String id) {
        return "{\"recommendationId\":\"" + id + "\",\"decision\":\"ACCEPTED\"}";
    }

    /** 추천 요청을 처리하는 동안처럼 로그인 문맥을 넣고 부른다. */
    private String record(Login login, Map<String, Object> input) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            login.principal(), null, login.principal().getAuthorities()));
        try {
            return service.record(input);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void send(Login login, String equipmentId, String decision, String fields) throws Exception {
        String id = record(login, recommendation("60", equipmentId));
        submit(login, "{\"recommendationId\":\"" + id + "\",\"decision\":\"" + decision + "\"," + fields + "}")
            .andExpect(status().isOk());
    }

    /** 기록 시각을 정할 수 있게 직접 넣는다. */
    private String result(String userId, String version, LocalDateTime recordedAt, String decision, String weightKg,
                          Integer reps) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO weight_recommendations (recommendation_id, user_id, exercise_id, weight_kg, min_reps,"
                + " max_reps, exploration, blocked, engine_version, created_at)"
                + " VALUES (?, ?, '101', 60, 8, 12, 0, 0, ?, ?)", id, userId, version, recordedAt);
        jdbc.update("INSERT INTO weight_feedback (recommendation_id, decision, actual_weight_kg, actual_reps,"
            + " recorded_at) VALUES (?, ?, ?, ?, ?)", id, decision, weightKg, reps, recordedAt);
        return id;
    }

    private List<String> consenting(int people) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < people; i++) {
            String userId = newLogin().userId();
            assertThat(analytics.changeConsent(userId, true)).isTrue();
            ids.add(userId);
        }
        return ids;
    }

    private List<Map<String, Object>> weekly(String version) {
        return jdbc.query("SELECT * FROM weight_feedback_weekly WHERE engine_version = ?", (rs, n) -> {
            Map<String, Object> row = new HashMap<>();
            for (String column : Arrays.asList("result_count", "adopted", "modified", "rejected", "target_met",
                "too_light", "too_heavy", "failures")) {
                row.put(column, rs.getLong(column));
            }
            row.put("week_start", rs.getObject("week_start", LocalDate.class));
            row.put("engine_version", rs.getString("engine_version"));
            row.put("mean_absolute_error_kg", rs.getBigDecimal("mean_absolute_error_kg"));
            return row;
        }, version);
    }

    private Login newLogin() {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), "synthetic-" + UUID.randomUUID());
        PrincipalDetails principal = new PrincipalDetails(user, Map.of(), socialAccountId);
        return new Login(user.getUserId(), principal, tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null));
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, Login login) {
        return request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + login.token());
    }

    private ResultActions read(Login login, String path) throws Exception {
        return mockMvc.perform(bearer(get(path), login));
    }

    private ResultActions submit(Login login, String body) throws Exception {
        return mockMvc.perform(bearer(post(FEEDBACK), login).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions consent(Login login, String enabled) throws Exception {
        return mockMvc.perform(bearer(put(CONSENT), login).contentType(MediaType.APPLICATION_JSON)
            .content("{\"enabled\":" + enabled + "}"));
    }

    private JsonNode body(ResultActions response) throws Exception {
        return json.readTree(response.andReturn().getResponse().getContentAsByteArray());
    }

    private int results(String recommendationId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM weight_feedback WHERE recommendation_id = ?",
            Integer.class, recommendationId);
    }

    private LocalDateTime consentStart(Login login) {
        return jdbc.queryForObject("SELECT changed_at FROM weight_analytics_consents WHERE user_id = ?",
            LocalDateTime.class, login.userId());
    }
}
