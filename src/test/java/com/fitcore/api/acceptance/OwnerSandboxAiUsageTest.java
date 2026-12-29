package com.fitcore.api.acceptance;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AI used in the sandbox is the real owner's use. Diet parsing allows ten calls a day for each person. */
class OwnerSandboxAiUsageTest extends SandboxPaidSupport {
    private static final int DIET_PER_DAY = 10;

    @Autowired RoutineDraftRepository drafts;

    @Test
    void switchingAndResettingNeverAddOrReturnAnyDailyUse() throws Exception {
        List<Actor> everyone = List.of(owner, coach, first, second);
        for (int call = 0; call < DIET_PER_DAY; call++) {
            askAi(everyone.get(call % everyone.size())).andExpect(status().isOk());
        }
        expectExhausted(everyone);

        var before = financialRows();
        reset().andExpect(status().isOk());
        assertThat(financialRows()).as("A reset keeps every count, reservation and dispatch").isEqualTo(before);
        expectExhausted(everyone);

        assertThat(sent).hasSize(DIET_PER_DAY);
        assertThat(jdbc.queryForList("SELECT DISTINCT user_id FROM ai_request_limits"
            + " WHERE user_id IS NOT NULL AND user_id IN (?, ?, ?, ?)", String.class,
            owner.id, coach.id, first.id, second.id)).containsExactly(owner.id);
        assertThat(rows(personaIds(), true).get("AI_REQUEST_LIMITS")).as("No bucket names a persona").isEmpty();
        askAi(member).andExpect(status().isOk());
    }

    @Test
    void simultaneousCallsFromEveryPersonaShareTheSameLimit() throws Exception {
        List<Actor> everyone = List.of(owner, coach, first, second);
        List<Callable<Integer>> calls = IntStream.range(0, 24).<Callable<Integer>>mapToObj(call ->
            () -> askAi(everyone.get(call % everyone.size())).andReturn().getResponse().getStatus()).toList();
        int accepted = 0;
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (var answer : pool.invokeAll(calls, 60, TimeUnit.SECONDS)) {
                if (answer.get() == 200) accepted++;
            }
        }
        assertThat(accepted).isPositive().isLessThanOrEqualTo(DIET_PER_DAY);
        assertThat(sent).hasSize(accepted);
        assertThat(rows(personaIds(), true).get("AI_REQUEST_LIMITS")).isEmpty();
    }

    /** The report hides groups of fewer than ten people. One owner must not look like four of them. */
    @Test
    void qualityStatisticsCountTheOwnerAsOnePersonAndSkipSyntheticCorrections() throws Exception {
        int calls = dietCalls();
        int people = dietPeople();
        for (Actor actor : List.of(owner, coach, first, second, member)) {
            askAi(actor).andExpect(status().isOk());
        }
        await(() -> dietCalls() == calls + 5);
        await(() -> dietPeople() == people + 2); // the owner and the real member

        String synthetic = agreeToQuality(first);
        String real = agreeToQuality(member);
        confirmEditedDraft(first);
        confirmEditedDraft(member); // one worker handles both in this order
        await(() -> corrections(real) == 1);
        assertThat(corrections(synthetic)).isZero();
    }

    private void expectExhausted(List<Actor> everyone) throws Exception {
        for (Actor actor : everyone) {
            askAi(actor).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
            for (var limit : body(actor.call(get("/api/trainer/ai-budget/me")).andExpect(status().isOk()))
                .required("limits")) {
                assertThat(limit.required("used").asInt())
                    .isEqualTo("DIET".equals(limit.required("feature").asText()) ? DIET_PER_DAY : 0);
            }
        }
    }

    private int dietCalls() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(call_count), 0) FROM trainer_privacy_ai_daily"
            + " WHERE feature = 'DIET'", Integer.class);
    }

    private int dietPeople() {
        return jdbc.queryForObject("SELECT COALESCE(MAX(contributors), 0) FROM trainer_privacy_ai_contributors"
            + " WHERE feature = 'DIET' AND reason_code = 'ALL'", Integer.class);
    }

    private int corrections(String key) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_corrections WHERE subject_key = ?",
            Integer.class, key);
    }

    private String agreeToQuality(Actor actor) throws Exception {
        agreeToService(actor);
        actor.call(put("/api/trainer/privacy/consents/QUALITY").contentType(MediaType.APPLICATION_JSON)
            .content(json.createObjectNode().put("version", ConsentPurpose.QUALITY.version()).put("confirmed", true)
                .toString())).andExpect(status().isOk());
        return jdbc.queryForObject("SELECT subject_key FROM trainer_privacy_consents WHERE user_id = ?"
            + " AND purpose = 'QUALITY' AND granted = 1", String.class, actor.id);
    }

    private void confirmEditedDraft(Actor actor) throws Exception {
        RoutineBlock block = new RoutineBlock();
        block.setExerciseId("30");
        AiRoutineResponse response = new AiRoutineResponse();
        response.setRoutineBlocks(List.of(block));
        finalizeRoutine(actor, drafts.saveAndFlush(RoutineDraftEntity.builder()
            .userId(actor.id).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).adapterRequestSnapshot(Map.of("synthetic", true))
            .responsePayloadSnapshot(response).rationaleSummary(List.of()).build()).getId());
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        for (int retry = 0; retry < 200; retry++) {
            if (condition.call()) return;
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for the quality worker");
    }
}
