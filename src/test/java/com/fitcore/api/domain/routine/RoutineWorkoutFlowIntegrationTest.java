package com.fitcore.api.domain.routine;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.workout.service.WorkoutSessionService;
import com.fitcore.api.global.error.exception.BusinessException;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.mockito.Mockito.verifyNoInteractions;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import com.fitcore.api.domain.trainer.privacy.AiFeature;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class RoutineWorkoutFlowIntegrationTest {

    @Autowired
    private WorkoutSessionService workouts;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private SecurityUtils securityUtils;

    @MockitoBean
    private AiClient aiClient;

    @MockitoBean
    private AiQualityHook quality;

    @MockitoBean
    private RestClient aiRestClient;

    @Test
    void legacyPreviewBindsAuthenticatedUserAndValidatesUpstreamFallback() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("owner");
        when(aiClient.generateRoutine(any(), any())).thenThrow(new RuntimeException("timeout"));
        mockMvc.perform(post("/api/ai/generate-routine").contentType(MediaType.APPLICATION_JSON).content("""
            {"userId":"other","user_id":"other","timeAvailableMin":45,"targetMuscles":["chest"],
             "equipment":["BODYWEIGHT"],"painAreas":[],"domsData":{}}
            """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.routineDraftId").isNotEmpty())
            .andExpect(jsonPath("$.generationStatus").value("failed"))
            .andExpect(jsonPath("$.statusReasonCode").value("emptyCandidate"));
        var captor = ArgumentCaptor.forClass(AiRoutineRequest.class);
        verify(aiClient).generateRoutine(captor.capture(), any());
        verify(quality).recordCall(eq("owner"), eq(AiFeature.ROUTINE), eq(GenerationStatus.failed),
            eq(StatusReasonCode.emptyCandidate), anyLong());
        Assertions.assertThat(captor.getValue().getUserId()).isEqualTo("owner");
    }

    @Test
    void generateFinalizeWorkoutFlowPersistsThroughPublicContract() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        when(aiClient.generateRoutine(any(), any())).thenReturn(successAiResponse());

        String generateResponse = mockMvc.perform(post("/api/routines/generate")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "targetSplitLabel":"push",
                      "targetMuscles":["chest","triceps"],
                      "readinessLevel":"normal",
                      "timeAvailableMin":60,
                      "currentPainAreas":[],
                      "currentDoms":[],
                      "unavailableEquipment":[],
                      "goal":"hypertrophy",
                      "userNote":"demo"
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("success"))
            .andExpect(jsonPath("$.routineBlocks[0].prescription[0].setIndex").value(1))
            .andReturn()
            .getResponse()
            .getContentAsString();

        ArgumentCaptor<AiRoutineRequest> aiRequestCaptor = ArgumentCaptor.forClass(AiRoutineRequest.class);
        verify(aiClient).generateRoutine(aiRequestCaptor.capture(), any());
        Assertions.assertThat(aiRequestCaptor.getValue().getTargetMuscles())
            .containsExactly("chest", "triceps");

        JsonNode generated = objectMapper.readTree(generateResponse);
        String draftId = generated.get("routineDraftId").asText();

        String finalizeResponse = mockMvc.perform(post("/api/routines/drafts/{routineDraftId}/finalize", draftId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "targetWorkoutDate":"2026-05-18",
                      "finalRoutinePayload":{
                        "generationStatus":"success",
                        "statusReasonCode":"none",
                        "fallback":false,
                        "totalEstimatedTime":45,
                        "summaryTitle":"demo routine",
                        "rationaleSummary":["demo"],
                        "warnings":[],
                        "routineBlocks":[{
                          "order":1,
                          "exerciseId":"barbell_bench_press",
                          "exerciseName":"Barbell Bench Press",
                          "primaryMuscles":["chest"],
                          "defaultRestSec":120,
                          "exerciseRationale":"demo",
                          "prescription":[{
                            "setIndex":1,
                            "setType":"working",
                            "targetReps":8,
                            "targetWeightKg":70,
                            "targetRir":2,
                            "targetRestSec":120
                          }]
                        }]
                      },
                      "acceptedWithoutEdits":true,
                      "userEditSummary":[]
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.routineDraftId").value(draftId))
            .andReturn()
            .getResponse()
            .getContentAsString();

        verify(quality).recordCall(eq("member-001"), eq(AiFeature.ROUTINE), eq(GenerationStatus.success),
            eq(StatusReasonCode.none), anyLong());
        verify(quality).recordRoutineCorrections(eq("member-001"), anyList(), anyList());
        String finalId = objectMapper.readTree(finalizeResponse).get("routineFinalId").asText();

        mockMvc.perform(post("/api/workouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "workoutDate":"2026-05-18",
                      "splitLabel":"push",
                      "sourceRoutineFinalId":"%s",
                      "timeAvailableMin":60,
                      "durationMin":45,
                      "readinessLevel":"normal",
                      "currentPainAreas":[],
                      "currentDoms":[],
                      "unavailableEquipment":[],
                      "sets":[{
                        "exerciseOrder":1,
                        "exerciseId":"barbell_bench_press",
                        "exerciseNameSnapshot":"Barbell Bench Press",
                        "setIndex":1,
                        "setType":"working",
                        "trackingMode":"weightReps",
                        "weightKg":70,
                        "reps":8,
                        "rir":2,
                        "isFailure":false,
                        "restSec":120
                      }]
                    }
                    """.formatted(finalId)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.sourceRoutineFinalId").value(finalId))
            .andExpect(jsonPath("$.sets[0].exerciseOrder").value(1));
    }

    @Test
    void workoutRejectsMissingSetsWithBadRequestInsteadOfServerError() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");

        mockMvc.perform(post("/api/workouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "workoutDate":"2026-05-18",
                      "splitLabel":"push"
                    }
                    """))
            .andExpect(status().isBadRequest());
    }

    @Test
    void aiFailureFallbackUsesSpreadsheetSlugs() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        when(aiClient.generateRoutine(any(), any())).thenThrow(new RuntimeException("timeout"));

        mockMvc.perform(post("/api/routines/generate")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "targetSplitLabel":"push",
                      "targetMuscles":["chest","triceps"],
                      "readinessLevel":"normal",
                      "timeAvailableMin":60,
                      "currentPainAreas":[],
                      "currentDoms":[],
                      "unavailableEquipment":[],
                      "goal":"hypertrophy",
                      "userNote":"demo"
                    }
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.routineBlocks[0].primaryMuscles[0]").value("chest"))
            .andExpect(jsonPath("$.routineBlocks[0].primaryMuscles[1]").value("triceps"))
            .andExpect(jsonPath("$.routineBlocks[0].equipmentType").value("BODYWEIGHT"))
            // exerciseName is the Korean catalog name (exercise_tier.name_kr), not name_en.
            .andExpect(jsonPath("$.routineBlocks[0].exerciseName").value(matchesPattern(".*[가-힣].*")))
            .andExpect(jsonPath("$.rationaleSummary[0]").value(matchesPattern("^[^A-Za-z]*(AI[^A-Za-z]*)*$")));
    }

    @Test
    void sessionReadAndDeleteAreOwnerScoped() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("owner");
        var response = mockMvc.perform(post("/api/workouts")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"workoutDate":"2026-05-18","sets":[{"exerciseOrder":1,"exerciseId":"sample",
                     "exerciseNameSnapshot":"Test","setIndex":1,"reps":5}]}
                    """))
            .andExpect(status().isCreated()).andReturn().getResponse();
        String id = objectMapper.readTree(response.getContentAsByteArray()).path("id").asText();
        when(securityUtils.getCurrentUserId()).thenReturn("other");
        mockMvc.perform(get("/api/workouts/{id}", id))
            .andExpect(status().isNotFound());
        Assertions.assertThatThrownBy(() -> workouts.deleteWorkoutSession(id))
            .isInstanceOf(BusinessException.class);
        when(securityUtils.getCurrentUserId()).thenReturn("owner");
        Assertions.assertThat(workouts.getWorkoutSessionById(id).getSets()).hasSize(1);
        workouts.deleteWorkoutSession(id);
        Assertions.assertThatThrownBy(() -> workouts.getWorkoutSessionById(id))
            .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{", "{\"workoutDate\":\"bad-date\"}", "{\"workoutDate\":\"2026-05-18\",\"sets\":[null]}",
        """
        {"workoutDate":"2026-05-18","sets":[
         {"exerciseOrder":1,"exerciseId":"test","exerciseNameSnapshot":"Test","setIndex":1,"reps":5},
         {"exerciseOrder":1,"exerciseId":"test","exerciseNameSnapshot":"Test","setIndex":1,"reps":6}]}
        """,
        """
        {"workoutDate":"2026-05-18","sets":[
         {"exerciseOrder":1,"exerciseId":"test","exerciseNameSnapshot":"Test","setIndex":1,"reps":5,"rpe":11}]}
        """
    })
    void malformedOrAmbiguousWorkoutIsBadRequest(String json) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("owner");
        mockMvc.perform(post("/api/workouts").contentType(MediaType.APPLICATION_JSON).content(json))
            .andExpect(status().isBadRequest());
    }

    @Autowired
    private RoutineDraftRepository drafts;

    private static final String GENERATE = """
        {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal",
         "timeAvailableMin":60,"goal":"hypertrophy"%s}
        """;

    private org.springframework.test.web.servlet.ResultActions generate(String extras) throws Exception {
        return mockMvc.perform(post("/api/routines/generate")
            .contentType(MediaType.APPLICATION_JSON).content(GENERATE.formatted(extras)));
    }

    @Test
    void missingEquipmentIsAnEmptyListAndDatedDomsSurvivePersistence() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        when(aiClient.generateRoutine(any(), any())).thenReturn(successAiResponse());
        var result = generate("""
            ,"currentDoms":[{"bodyPart":"chest","level":"mild","recordedAt":"2026-05-18"}]
            """).andExpect(status().isOk()).andReturn().getResponse();
        var id = objectMapper.readTree(result.getContentAsByteArray()).path("routineDraftId").asText();
        var draft = drafts.findById(id).orElseThrow();
        Assertions.assertThat(draft.getAdapterRequestSnapshot().get("equipment")).isEqualTo(List.of());
        Assertions.assertThat(draft.getRequestPayloadSnapshot().getCurrentDoms().getFirst().getRecordedAt())
            .isEqualTo("2026-05-18");
    }

    @Test
    void demoCannotReuseSharedProfileOrPersistSensitiveDraft() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("demo-user-001");
        when(aiClient.generateRoutine(any(), any())).thenReturn(successAiResponse());
        var result = generate("").andExpect(status().isOk()).andExpect(jsonPath("$.routineDraftId").isNotEmpty())
            .andReturn().getResponse();
        var id = objectMapper.readTree(result.getContentAsByteArray()).path("routineDraftId").asText();
        Assertions.assertThat(drafts.existsById(id)).isFalse();
        var captor = ArgumentCaptor.forClass(AiRoutineRequest.class);
        verify(aiClient).generateRoutine(captor.capture(), any());
        Assertions.assertThat(captor.getValue().getUserId()).isNull();
        Assertions.assertThat(captor.getValue().getPreferredExerciseIds()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        ",\"currentDoms\":[null]", ",\"currentPainAreas\":[null]",
        ",\"targetSplitLabel\":\"12345678901234567890123456789012345678901234567890123456789012345\""
    })
    void invalidGenerateIsRejectedBeforeAi(String extras) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        generate(extras).andExpect(status().isBadRequest());
        verifyNoInteractions(aiClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        ",\"unavailableEquipment\":[\"BODYWEIGHT\"]",
        ",\"currentPainAreas\":[\"front-deltoids\",\"forearm\"]",
        ",\"currentDoms\":[{\"bodyPart\":\"chest\",\"level\":\"severe\"}]"
    })
    void noSafeCatalogEntryCannotBeBypassedByTemplate(String extras) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        when(aiClient.generateRoutine(any(), any())).thenThrow(new RuntimeException("timeout"));
        generate(extras).andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("failed"))
            .andExpect(jsonPath("$.statusReasonCode").value("emptyCandidate"))
            .andExpect(jsonPath("$.isFallback").value(false))
            .andExpect(jsonPath("$.routineBlocks").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "index", "equipment", "title", "null", "weight", "rest", "rir"})
    void unsafeUpstreamResultUsesRenderReadyCatalogFallback(String defect) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        var ai = successAiResponse();
        switch (defect) {
            case "empty" -> ai.setRoutineBlocks(List.of());
            case "index" -> ai.getRoutineBlocks().getFirst().getPrescription().getFirst().setSetIndex(0);
            case "equipment" -> ai.getRoutineBlocks().getFirst().setEquipmentType("BARBELL, BENCH");
            case "title" -> ai.setSummaryTitle(" ");
            case "weight" -> ai.getRoutineBlocks().getFirst().getPrescription().getFirst().setTargetWeightKg(BigDecimal.valueOf(-5));
            case "rest" -> ai.getRoutineBlocks().getFirst().getPrescription().getFirst().setTargetRestSec(601);
            case "rir" -> ai.getRoutineBlocks().getFirst().getPrescription().getFirst().setTargetRir(11);
            case "null" -> ai = null;
        }
        when(aiClient.generateRoutine(any(), any())).thenReturn(ai);
        generate(",\"unavailableEquipment\":[\"BARBELL\"]").andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("fallback"))
            .andExpect(jsonPath("$.statusReasonCode").value("ai_schema_mismatch"))
            .andExpect(jsonPath("$.isFallback").value(true))
            .andExpect(jsonPath("$.summaryTitle").isNotEmpty())
            .andExpect(jsonPath("$.rationaleSummary").isNotEmpty())
            .andExpect(jsonPath("$.warnings").isNotEmpty())
            .andExpect(jsonPath("$.routineBlocks[0].prescription[0].setIndex").value(1));
    }

    @Test
    void retryOfHiddenFinalizeReturnsSameRecordAndConflictingEditsAreRejected() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        var manual = mockMvc.perform(post("/api/routines/drafts/manual")).andExpect(status().isOk())
            .andReturn().getResponse();
        var draftId = objectMapper.readTree(manual.getContentAsByteArray()).path("routineDraftId").asText();
        String path = "/api/routines/drafts/" + draftId + "/finalize";
        String payload = """
            {"targetWorkoutDate":"2026-05-18","acceptedWithoutEdits":false,"userEditSummary":[],
             "finalRoutinePayload":{"routineBlocks":[{"order":1,"exerciseId":"47","exerciseName":"Push-up",
                 "prescription":[{"setIndex":1,"targetReps":8,"targetWeightKg":67.5}]}]}}
            """;
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
            .content(payload.replace("Index\":1", "Index\":0"))).andExpect(status().isBadRequest());
        var first = mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(payload))
            .andExpect(status().isOk()).andReturn().getResponse();
        var id = objectMapper.readTree(first.getContentAsByteArray()).path("routineFinalId").asText();
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(payload))
            .andExpect(status().isOk()).andExpect(jsonPath("$.routineFinalId").value(id));
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(payload.replace("67.5", "50")))
            .andExpect(status().isConflict());
        when(securityUtils.getCurrentUserId()).thenReturn("other");
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(payload))
            .andExpect(status().isForbidden());
    }

    @Autowired
    private UserRepository users;

    @Test
    void backfilledWorkoutRespectsActualDateAndNeverReplacesMoreRecentDoms() throws Exception {
        var profile = users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build());
        when(securityUtils.getCurrentUserId()).thenReturn(profile.getUserId());
        for (int daysAgo : List.of(1, 4)) {
            mockMvc.perform(post("/api/workouts").contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"workoutDate":"%s","sets":[{"exerciseOrder":1,"exerciseId":"47",
                     "exerciseNameSnapshot":"Push-up","setIndex":1,"reps":5}]}
                    """.formatted(LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(daysAgo))))
                .andExpect(status().isCreated());
            mockMvc.perform(get("/api/users/condition"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doms[0].bodyPart").value("chest"))
                .andExpect(jsonPath("$.doms[0].level").value("mild"))
                .andExpect(jsonPath("$.doms[0].recordedAt").value(LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(1).toString()));
        }
    }

    @Test
    void editingDietTimePreservesUneditableMicronutrientsAndOwner() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("nutrition-owner");
        var result = mockMvc.perform(post("/api/diet-logs").contentType(MediaType.APPLICATION_JSON)
            .content("""
                [{"logDate":"2026-05-14","foodName":"test","source":"db","kcal":300,
                  "sugarG":4.5,"fiberG":1.2,"sodiumMg":90}]
                """)).andExpect(status().isCreated()).andReturn().getResponse();
        String id = objectMapper.readTree(result.getContentAsByteArray()).get(0).path("id").asText();
        String edit = """
            {"foodName":"test","kcal":300,"loggedAt":"08:00"}
            """;
        when(securityUtils.getCurrentUserId()).thenReturn("other");
        mockMvc.perform(put("/api/diet-logs/{id}", id).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isNotFound());
        when(securityUtils.getCurrentUserId()).thenReturn("nutrition-owner");
        mockMvc.perform(put("/api/diet-logs/{id}", id).contentType(MediaType.APPLICATION_JSON).content(edit))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sugarG").value(4.5))
            .andExpect(jsonPath("$.fiberG").value(1.2)).andExpect(jsonPath("$.sodiumMg").value(90));
        mockMvc.perform(get("/api/diet-logs/summary").param("date", "2026-05-14"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totalSodiumMg").value(90));
        mockMvc.perform(put("/api/diet-logs/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(edit.replace("test", "different food")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sodiumMg").isEmpty());
    }

    @Test
    void catalogFallbackDoesNotRepeatTheSameNamedExercise() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        when(aiClient.generateRoutine(any(), any())).thenThrow(new RuntimeException("timeout"));
        var response = generate("").andExpect(status().isOk()).andReturn().getResponse();
        var names = objectMapper.readTree(response.getContentAsByteArray()).path("routineBlocks")
            .findValuesAsText("exerciseName");
        Assertions.assertThat(names).isNotEmpty().doesNotHaveDuplicates();
    }

    @ParameterizedTest
    @ValueSource(strings = {"어깨", "shoulders", "팔꿈치", "wrist"})
    void jointPainAliasesAreEnforcedEvenWhenTheModelIsOffline(String area) throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        when(aiClient.generateRoutine(any(), any())).thenThrow(new RuntimeException("timeout"));
        generate(",\"currentPainAreas\":[\"" + area + "\"]").andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("failed"))
            .andExpect(jsonPath("$.statusReasonCode").value("emptyCandidate"));
    }

    @Test
    void catalogTriggersApplyWhenUpstreamOmitsTheAffectedMuscle() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("member-001");
        var result = successAiResponse();
        result.getRoutineBlocks().getFirst().setExerciseId("47");
        when(aiClient.generateRoutine(any(), any())).thenReturn(result);
        generate(",\"currentPainAreas\":[\"forearm\"]").andExpect(status().isOk())
            .andExpect(jsonPath("$.statusReasonCode").value("emptyCandidate"));
    }

    private static final Path GOLDEN = Path.of("..", "docs", "ops", "golden-examples");

    static boolean hasWorkspaceExamples() {
        return Files.isDirectory(GOLDEN);
    }

    @Test
    @EnabledIf("hasWorkspaceExamples")
    void workspaceGoldenFlowMatchesAdapterAndHiddenWrite() throws Exception {
        when(securityUtils.getCurrentUserId()).thenReturn("user-demo-001");
        when(aiClient.generateRoutine(any(), any())).thenReturn(objectMapper.readValue(
            GOLDEN.resolve("generate.response.success.golden.json").toFile(), AiRoutineResponse.class));

        var response = mockMvc.perform(post("/api/routines/generate").contentType(MediaType.APPLICATION_JSON)
                .content(Files.readAllBytes(GOLDEN.resolve("generate.request.golden.json"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.generationStatus").value("success"))
            .andExpect(jsonPath("$.isFallback").value(false)).andReturn().getResponse();
        var captor = ArgumentCaptor.forClass(AiRoutineRequest.class);
        verify(aiClient).generateRoutine(captor.capture(), any());
        JsonNode adapter = objectMapper.valueToTree(captor.getValue());
        Assertions.assertThat(adapter).isEqualTo(objectMapper.readTree(GOLDEN.resolve("ai-adapter.request.golden.json").toFile()));
        String draftId = objectMapper.readTree(response.getContentAsByteArray()).path("routineDraftId").asText();

        var saved = mockMvc.perform(post("/api/routines/drafts/{id}/finalize", draftId).contentType(MediaType.APPLICATION_JSON)
                .content(Files.readAllBytes(GOLDEN.resolve("finalize.request.golden.json"))))
            .andExpect(status().isOk()).andReturn().getResponse();
        var workout = (com.fasterxml.jackson.databind.node.ObjectNode)
            objectMapper.readTree(GOLDEN.resolve("workout-save.request.golden.json").toFile());
        workout.put("sourceRoutineFinalId", objectMapper.readTree(saved.getContentAsByteArray()).path("routineFinalId").asText());
        mockMvc.perform(post("/api/workouts").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(workout)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.sets[0].setIndex").value(1));
    }

    private AiRoutineResponse successAiResponse() {
        Prescription prescription = new Prescription();
        prescription.setSetIndex(1);
        prescription.setSetType("working");
        prescription.setTargetReps(8);
        prescription.setTargetWeightKg(BigDecimal.valueOf(70));
        prescription.setTargetRir(2);
        prescription.setTargetRestSec(120);

        RoutineBlock block = new RoutineBlock();
        block.setOrder(1);
        block.setExerciseId("barbell_bench_press");
        block.setExerciseName("Barbell Bench Press");
        block.setPrimaryMuscles(List.of("chest"));
        block.setDefaultRestSec(120);
        block.setPrescription(List.of(prescription));
        block.setExerciseRationale("demo");
        block.setSubstitutionCandidates(List.of());

        return AiRoutineResponse.builder()
            .generationStatus(GenerationStatus.success)
            .statusReasonCode(StatusReasonCode.none)
            .isFallback(false)
            .totalEstimatedTime(45)
            .summaryTitle("demo routine")
            .rationaleSummary(List.of("demo"))
            .routineBlocks(List.of(block))
            .warnings(List.of())
            .build();
    }
}
