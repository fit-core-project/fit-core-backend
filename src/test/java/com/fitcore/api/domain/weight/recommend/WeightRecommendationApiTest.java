package com.fitcore.api.domain.weight.recommend;

import java.math.BigDecimal;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.domain.weight.feedback.WeightFeedbackService;
import com.fitcore.api.domain.weight.gym.WeightEquipmentService;
import com.fitcore.api.domain.weight.history.WeightHistoryService;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionService;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 실제 보안 필터, JSON 변환, DB 저장을 거친다. 엔진의 계산에는 기대지 않는다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WeightRecommendationApiTest {
    private static final String GENERATE = """
        {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal","timeAvailableMin":60,
         "goal":"hypertrophy"}
        """;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private SecurityUtils security;
    @MockitoBean
    private AiClient ai;
    @MockitoBean
    private RestClient aiRestClient;
    @MockitoBean
    private AiQualityHook quality;
    @MockitoBean
    private WeightHistoryService histories;
    @MockitoBean
    private WeightEquipmentService equipments;
    @MockitoBean
    private WeightPrescriptionService trainer;
    @MockitoBean
    private WeightFeedbackService feedback;
    @MockitoSpyBean
    private PaidAiGate gate;
    @MockitoSpyBean
    private WeightRecommendationService recommendations;

    @BeforeEach
    void setUp() throws Exception {
        when(security.getCurrentUserId()).thenReturn("member-weight");
        when(histories.current(anyString())).thenReturn(Map.of());
        when(equipments.current(anyString(), any())).thenReturn(Map.of());
        when(trainer.current(anyString())).thenReturn(Map.of());
        when(feedback.record(any())).thenReturn("rec-1");
        doNothing().when(gate).requireAccess();
        AdmissionFixture.admitWithoutCredits(gate);
        // AI 가 추천까지 지어내 보내도 서버의 추천으로 보이면 안 된다.
        when(ai.generateRoutine(any(), any())).thenReturn(json.readValue("""
            {"generationStatus":"success","statusReasonCode":"none","isFallback":false,"totalEstimatedTime":45,
             "summaryTitle":"demo","rationaleSummary":["demo"],"warnings":[],
             "routineBlocks":[{"order":1,"exerciseId":"30","exerciseName":"벤치프레스","primaryMuscles":["chest"],
               "defaultRestSec":120,"prescription":[{"setIndex":1,"setType":"working","targetReps":8,
                 "targetWeightKg":170,"targetRir":2,"targetRestSec":120,
                 "weightRecommendation":{"recommendationId":"forged","weightKg":170,"blocked":false}}]}]}
            """, AiRoutineResponse.class));
    }

    private ResultActions send(String path, String body) throws Exception {
        return mvc.perform(post(path).with(user("member")).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void bothEndpointsNeedALogin() throws Exception {
        mvc.perform(post("/api/weight/recommend").contentType(MediaType.APPLICATION_JSON)
            .content("{\"exerciseId\":\"30\"}")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/weight/members/m/feedback")).andExpect(status().isUnauthorized());
        verifyNoInteractions(histories, trainer, feedback);
    }

    @Test
    void aRecommendationHasExactlyTheAgreedFieldsAndNoWeightWithoutHistory() throws Exception {
        JsonNode body = read(send("/api/weight/recommend", """
            {"exerciseId":"30","exerciseName":"벤치프레스","setIndex":1,"targetReps":8,"targetRir":2,"readiness":"NORMAL",
             "sleepHours":7.5,"doms":1,"pain":false,"previousSets":[{"weightKg":60,"reps":8,"rir":2,"failed":false,
             "formIssue":false,"pain":false,"setType":"WORKING","restSeconds":120,"stopReason":null}]}
            """).andExpect(status().isOk()));
        assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder("recommendationId", "exerciseId",
            "weightKg", "confidence", "reasons", "exploration", "recent", "version", "blocked", "unit");
        assertThat(body.get("unit").isNull()).isTrue();
        assertThat(body.get("weightKg").isNull()).isTrue();
        assertThat(body.get("exploration").asBoolean()).isTrue();
        assertThat(body.get("recommendationId").asText()).isEqualTo("rec-1");
        verifyNoInteractions(ai);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}", "{\"exerciseId\":\" \"}", "{\"exerciseId\":\"30\",\"setIndex\":0}",
        "{\"exerciseId\":\"30\",\"targetReps\":0}", "{\"exerciseId\":\"30\",\"targetRir\":11}",
        "{\"exerciseId\":\"30\",\"readiness\":\"GREAT\"}", "{\"exerciseId\":\"30\",\"sleepHours\":25}",
        "{\"exerciseId\":\"30\",\"doms\":6}", "{\"exerciseId\":\"30\",\"previousSets\":[null]}",
        "{\"exerciseId\":\"30\",\"previousSets\":[{\"weightKg\":-1}]}",
        "{\"exerciseId\":\"30\",\"previousSets\":[{\"setType\":\"MAX\"}]}",
        "{\"exerciseId\":\"30\",\"previousSets\":[{\"unit\":\"LB\"}]}"
    })
    void invalidInputIsRejectedBeforeAnythingIsRead(String body) throws Exception {
        send("/api/weight/recommend", body).andExpect(status().isBadRequest());
        verifyNoInteractions(histories, equipments, trainer, feedback);
    }

    @Test
    void generatedRoutineDropsTheAiWeightAndForgedRecommendation() throws Exception {
        JsonNode set = read(send("/api/routines/generate", GENERATE).andExpect(status().isOk()))
            .at("/routineBlocks/0/prescription/0");
        assertThat(set.get("targetWeightKg").isNull()).isTrue();
        assertThat(set.at("/weightRecommendation/recommendationId").asText()).isEqualTo("rec-1");
        assertThat(set.at("/weightRecommendation/weightKg").isNull()).isTrue();
        assertThat(set.get("weightRecommendation").required("unit").isNull()).isTrue();
    }

    @Test
    void legacyPreviewUsesTheSameWeights() throws Exception {
        JsonNode set = read(send("/api/ai/generate-routine", """
            {"timeAvailableMin":45,"targetMuscles":["chest"],"equipment":[],"painAreas":[],"domsData":{}}
            """).andExpect(status().isOk())).at("/routineBlocks/0/prescription/0");
        assertThat(set.get("targetWeightKg").isNull()).isTrue();
        assertThat(set.at("/weightRecommendation/recommendationId").asText()).isEqualTo("rec-1");
    }

    @Test
    void theServerWeightIsSavedButTheRecommendationIsOnlyInTheResponse() throws Exception {
        doAnswer(call -> {
            List<RoutineBlock> blocks = call.getArgument(0);
            Prescription set = blocks.getFirst().getPrescription().getFirst();
            set.setTargetWeightKg(new BigDecimal("62.5"));
            var decided = new IdentityHashMap<Prescription, WeightRecommendation>();
            decided.put(set, new WeightRecommendation("rec-1", "30", 62.5, "HIGH", List.of("CODE"), false,
                List.of(new WeightRecommendation.Recent("2026-12-26", 60.0, 8, 2.0)), "weight-1", false));
            return decided;
        }).when(recommendations).overrideWeights(any(), any(), any());

        JsonNode draft = read(send("/api/routines/generate", GENERATE).andExpect(status().isOk())
            .andExpect(jsonPath("$.routineBlocks[0].prescription[0].targetWeightKg").value(62.5))
            .andExpect(jsonPath("$.routineBlocks[0].prescription[0].weightRecommendation.recent[0].date")
                .value("2026-12-26")));
        String draftId = draft.get("routineDraftId").asText();
        assertThat(jdbc.queryForObject("SELECT response_payload_snapshot FROM routine_drafts WHERE routine_draft_id = ?",
            String.class, draftId)).contains("62.5").doesNotContain("weightRecommendation").doesNotContain("2026-12-26");

        // 화면은 받은 세트를 그대로 돌려보낸다. 추천이 붙어 있어도, 다시 보낼 때 달라져도 같은 루틴이다.
        ObjectNode payload = json.createObjectNode();
        payload.set("routineBlocks", draft.get("routineBlocks"));
        ObjectNode request = json.createObjectNode();
        request.put("targetWorkoutDate", "2026-12-29").put("acceptedWithoutEdits", true);
        request.set("finalRoutinePayload", payload);
        String path = "/api/routines/drafts/" + draftId + "/finalize";
        String finalId = read(send(path, request.toString()).andExpect(status().isOk())).get("routineFinalId").asText();
        ((ObjectNode) payload.at("/routineBlocks/0/prescription/0/weightRecommendation")).put("weightKg", 400);
        send(path, request.toString()).andExpect(status().isOk())
            .andExpect(jsonPath("$.routineFinalId").value(finalId));
        assertThat(jdbc.queryForObject("SELECT final_routine_payload FROM routine_finals WHERE routine_final_id = ?",
            String.class, finalId)).contains("62.5").doesNotContain("weightRecommendation");
    }

    @Test
    void aTrainerSeesFeedbackAsAPlainArrayOnlyWhenAllowed() throws Exception {
        when(feedback.forMember("m")).thenReturn(List.of(Map.of("recommendationId", "rec-1", "decision", "ACCEPTED")));
        mvc.perform(get("/api/weight/members/m/feedback").with(user("trainer"))).andExpect(status().isOk())
            .andExpect(content().json("[{\"recommendationId\":\"rec-1\",\"decision\":\"ACCEPTED\"}]"));

        doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND)).when(trainer).requireTrainerRead("other");
        mvc.perform(get("/api/weight/members/other/feedback").with(user("trainer"))).andExpect(status().isNotFound());
        verify(feedback, never()).forMember("other");
    }
}
