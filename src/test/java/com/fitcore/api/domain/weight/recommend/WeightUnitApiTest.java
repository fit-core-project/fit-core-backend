package com.fitcore.api.domain.weight.recommend;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 장비 등록부터 추천과 루틴 응답까지 실제 기록, 장비, 엔진, DB 로 단위를 확인한다. AI 만 대신하고 모두 합성 자료다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WeightUnitApiTest {
    private static final String BENCH = "30";
    /** 단위가 생기기 전의 앱이 보내는 본문 그대로다. */
    private static final String LEGACY_ASK = """
        {"exerciseId":"30","setIndex":2,"targetReps":10,"targetRir":2,"readiness":"NORMAL",
         "previousSets":[{"weightKg":62.5,"reps":11,"rir":1,"setType":"WORKING"}]}
        """;
    private static final String FIRST_SET = "{\"exerciseId\":\"30\",\"targetReps\":10,\"targetRir\":2}";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private UserRepository users;
    @Autowired
    private TokenProvider tokens;
    @MockitoBean
    private AiClient ai;
    @MockitoBean
    private RestClient aiRestClient;
    @MockitoBean
    private AiQualityHook quality;
    @MockitoSpyBean
    private PaidAiGate gate;

    private String member;

    /** 60kg 을 두 번 연속 목표 횟수까지 했다. 단위를 알면 다음은 62.5kg 이다. */
    @BeforeEach
    void trainedTwice() throws Exception {
        doNothing().when(gate).requireAccess();
        AdmissionFixture.admitWithoutCredits(gate);
        when(ai.generateRoutine(any(), any())).thenReturn(json.readValue("""
            {"generationStatus":"success","statusReasonCode":"none","isFallback":false,"totalEstimatedTime":45,
             "summaryTitle":"demo","rationaleSummary":["demo"],"warnings":[],
             "routineBlocks":[{"order":1,"exerciseId":"30","exerciseName":"벤치프레스","primaryMuscles":["chest"],
               "defaultRestSec":120,"prescription":[{"setIndex":1,"setType":"working","targetReps":10,
                 "targetWeightKg":170,"targetRir":2,"targetRestSec":120}]}]}
            """, AiRoutineResponse.class));
        member = users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test")
            .nickname("n" + UUID.randomUUID().toString().substring(0, 8)).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET goal_type = 'hypertrophy' WHERE user_id = ?", member);
        for (int daysAgo : List.of(4, 2)) {
            workout(daysAgo, "60", null);
        }
    }

    @Test
    void anAppThatNeverHeardOfUnitsKeepsItsWeights() throws Exception {
        assertThat(register("").required("unit").asText()).isEqualTo("KG");

        JsonNode next = recommend(LEGACY_ASK);
        assertThat(next.required("unit").asText()).isEqualTo("KG");
        assertThat(next.required("weightKg").decimalValue()).isEqualByComparingTo("62.5");
        assertThat(next.required("recent")).hasSize(2);

        JsonNode set = generatedSet();
        assertThat(set.required("targetWeightKg").decimalValue()).isEqualByComparingTo("62.5");
        assertThat(set.required("weightRecommendation").required("unit").asText()).isEqualTo("KG");
    }

    @Test
    void equipmentFromBeforeUnitsGetsNoNumberInsteadOfAGuessedOne() throws Exception {
        register("");
        jdbc.update("UPDATE weight_equipment SET unit = NULL WHERE user_id = ?", member);
        for (JsonNode unknown : List.of(recommend(LEGACY_ASK), recommend(FIRST_SET),
            generatedSet().required("weightRecommendation"))) {
            assertNoNumber(unknown, "UNIT_UNKNOWN");
            assertThat(unknown.required("unit").isNull()).isTrue();
        }
        assertThat(generatedSet().required("targetWeightKg").isNull()).isTrue();
    }

    @Test
    void perHandAndAssistanceNeverInheritTheBarbellsKilograms() throws Exception {
        String barbell = register("").required("id").asText();
        for (String unit : List.of("PER_HAND_KG", "ASSIST_KG")) {
            register(",\"unit\":\"" + unit + "\"");
            for (JsonNode answer : List.of(recommend(LEGACY_ASK), recommend(FIRST_SET),
                generatedSet().required("weightRecommendation"))) {
                assertNoNumber(answer, "UNIT_MISMATCH");
                assertThat(answer.required("unit").asText()).isEqualTo(unit);
                assertThat(answer.required("recent")).isEmpty();
            }
            assertThat(generatedSet().required("targetWeightKg").isNull()).isTrue();
        }
        // 이제 기록의 60 이 전체인지 한 손인지 보조인지 알 수 없다. 바벨을 다시 골라도 마찬가지다.
        JsonNode again = recommend("{\"exerciseId\":\"30\",\"equipmentId\":\"" + barbell + "\"}");
        assertNoNumber(again, "UNIT_UNKNOWN");
        assertThat(again.required("unit").asText()).isEqualTo("KG");
    }

    @Test
    void painInALogOfAnotherUnitIsStillSeen() throws Exception {
        workout(1, "60", "[\"chest\"]");
        register(",\"unit\":\"PER_HAND_KG\"");
        JsonNode answer = recommend(FIRST_SET);
        assertNoNumber(answer, "UNIT_MISMATCH");
        assertThat(answer.required("reasons").toString()).contains("RECENT_PAIN");
    }

    private static void assertNoNumber(JsonNode recommendation, String reason) {
        assertThat(recommendation.required("weightKg").isNull()).isTrue();
        assertThat(recommendation.required("confidence").asText()).isEqualTo("LOW");
        assertThat(recommendation.required("reasons").toString()).contains("\"" + reason + "\"");
    }

    private JsonNode register(String unit) throws Exception {
        return send("/api/weight/equipment", """
            {"gymName":"synthetic gym","alias":"bench","exerciseId":"30","unitKg":2.5,"weightsKg":[],"selected":true,
             "sharedWithTrainer":false%s}""".formatted(unit));
    }

    private JsonNode recommend(String body) throws Exception {
        return send("/api/weight/recommend", body);
    }

    private JsonNode generatedSet() throws Exception {
        return send("/api/routines/generate", """
            {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal","timeAvailableMin":60,
             "goal":"hypertrophy"}""").at("/routineBlocks/0/prescription/0");
    }

    private void workout(int daysAgo, String kg, String painAreas) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, current_pain_areas)"
            + " VALUES (?, ?, ?, ?)", id, member, LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(daysAgo), painAreas);
        for (int index = 1; index <= 3; index++) {
            jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rir) VALUES (?, ?, 1, ?, 'x', ?, 'working',"
                + " ?, 12, 2)", UUID.randomUUID().toString(), id, BENCH, index, new BigDecimal(kg));
        }
    }

    private JsonNode send(String path, String body) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(member).orElseThrow()), null, List.of()), null);
        var response = mvc.perform(post(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        JsonNode read = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as(String.valueOf(read)).isEqualTo(200);
        return read;
    }
}
