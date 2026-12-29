package com.fitcore.api.acceptance;

import java.util.ArrayList;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Every persona has the standard limits of one person. Diet parsing allows ten calls a day. */
class OwnerSandboxAiUsageTest extends SandboxPaidSupport {
    private static final int DIET_PER_DAY = 10;

    @Autowired RoutineDraftRepository drafts;

    @Test
    void everyPersonaHasItsOwnCountsAndNeitherSwitchingNorAResetReturnsAny() throws Exception {
        for (int call = 0; call < DIET_PER_DAY; call++) {
            askAi(first).andExpect(status().isOk());
        }
        askAi(second).andExpect(status().isOk());
        expectExhausted(first);
        expectUsage(second, "SANDBOX", "DIET", 10, 1, 9);
        expectUsage(coach, "SANDBOX", "DIET", 10, 0, 10);
        expectUsage(owner, "MASTER", "DIET", 10, 0, 10);

        var before = financialRows();
        List<String> ids = personaIds();
        reset().andExpect(status().isOk());
        assertThat(financialRows()).as("A reset keeps every count, reservation and dispatch").isEqualTo(before);
        assertThat(personas().stream().map(persona -> account(owner, persona.key).getUserId()).toList())
            .as("The counts stay with the same accounts").isEqualTo(ids);
        owner.call(post(SANDBOX)).andExpect(status().isOk());
        expectExhausted(first);
        for (Persona untouched : members.subList(2, members.size())) {
            expectUsage(untouched, "SANDBOX", "DIET", 10, 0, 10);
        }

        // One persona at its limit takes nothing from the others or from the real owner, and gives nothing back.
        for (Actor other : List.of(second, coach, owner, member)) {
            askAi(other).andExpect(status().isOk());
        }
        expectExhausted(first);
        expectUsage(second, "SANDBOX", "DIET", 10, 2, 8);
        expectUsage(coach, "SANDBOX", "DIET", 10, 1, 9);
        expectUsage(owner, "MASTER", "DIET", 10, 1, 10);
        assertThat(sent).hasSize(DIET_PER_DAY + 5);
    }

    /** The daily total and the per-feature count each stop a persona, whatever its connections are. */
    @Test
    void aPersonaCannotRefillItsLimitsByLeavingItsTrainer() throws Exception {
        alreadyUsed(first, "ACCOUNT", 100);
        alreadyUsed(second, "FEATURE:DIET", DIET_PER_DAY);
        for (Persona persona : List.of(first, second)) {
            askAi(persona).andExpect(status().isTooManyRequests());
            persona.call(delete(LINKS + "/{id}", onlyLink(persona))).andExpect(status().is2xxSuccessful());
            askAi(persona).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
        }
        assertThat(sent).isEmpty();
        assertThat(counted(first, "ACCOUNT")).isEqualTo(100);
        assertThat(counted(second, "FEATURE:DIET")).isEqualTo(DIET_PER_DAY);
        askAi(coach).andExpect(status().isOk());
    }

    @Test
    void simultaneousCallsNeverTakeAPersonaPastItsOwnLimitOrChargeAnyoneElse() throws Exception {
        List<Actor> everyone = List.of(owner, coach, first, second);
        List<Callable<Integer>> calls = IntStream.range(0, 56).<Callable<Integer>>mapToObj(call ->
            () -> askAi(everyone.get(call % everyone.size())).andReturn().getResponse().getStatus()).toList();
        int[] accepted = new int[everyone.size()];
        try (var pool = Executors.newFixedThreadPool(8)) {
            var answers = pool.invokeAll(calls, 60, TimeUnit.SECONDS);
            for (int call = 0; call < answers.size(); call++) {
                int answer = answers.get(call).get();
                if (answer == 200) accepted[call % everyone.size()]++;
                if (call % everyone.size() == 0) assertThat(answer).as("The owner has no own limit").isNotEqualTo(429);
            }
        }
        assertThat(sent).hasSize(IntStream.of(accepted).sum());
        for (int person = 0; person < accepted.length; person++) {
            Actor actor = everyone.get(person);
            assertThat(accepted[person]).isPositive();
            if (actor != owner) assertThat(accepted[person]).isLessThanOrEqualTo(DIET_PER_DAY);
            // A call can be counted and then refused for another reason, but it is never sent without being counted.
            assertThat(counted(actor, "FEATURE:DIET")).isGreaterThanOrEqualTo(accepted[person]);
            if (actor != owner) assertThat(counted(actor, "FEATURE:DIET")).isLessThanOrEqualTo(DIET_PER_DAY);
        }
    }

    /** The report hides groups of fewer than ten people. One owner must not look like a group of twelve. */
    @Test
    void qualityStatisticsCountTheOwnerAsOnePersonAndSkipSyntheticCorrections() throws Exception {
        int calls = dietCalls();
        int people = dietPeople();
        List<Actor> everyone = new ArrayList<>(List.of(owner, member));
        everyone.addAll(personas());
        for (Actor actor : everyone) {
            askAi(actor).andExpect(status().isOk());
        }
        await(() -> dietCalls() == calls + 13);
        await(() -> dietPeople() == people + 2); // the owner and the real member

        String synthetic = agreeToQuality(first);
        String real = agreeToQuality(member);
        confirmEditedDraft(first);
        confirmEditedDraft(member); // one worker handles both in this order
        await(() -> corrections(real) == 1);
        assertThat(corrections(synthetic)).isZero();
    }

    private void expectExhausted(Persona persona) throws Exception {
        askAi(persona).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
        expectUsage(persona, "SANDBOX", "DIET", DIET_PER_DAY, DIET_PER_DAY, 0);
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
