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
import com.fitcore.api.domain.trainer.credit.CreditFixture;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Every persona has counts of its own and, as the verified owner's, no limit of its own. Others get ten diet calls a day. */
class OwnerSandboxAiUsageTest extends SandboxPaidSupport {
    private static final int DIET_PER_DAY = 10;

    @Autowired RoutineDraftRepository drafts;

    @Test
    void everyPersonaHasItsOwnCountsAndNeitherSwitchingNorAResetReturnsAny() throws Exception {
        payForTheRealMember(25);
        for (int call = 0; call <= DIET_PER_DAY; call++) {
            askAi(first).andExpect(status().isOk());
        }
        askAi(second).andExpect(status().isOk());
        expectUsage(first, "SANDBOX_MEMBER", "DIET", 10, 11, 10);
        expectUsage(second, "SANDBOX_MEMBER", "DIET", 10, 1, 10);
        expectUsage(coach, "SANDBOX_TRAINER", "DIET", 10, 0, 10);
        expectUsage(owner, "MASTER", "DIET", 10, 0, 10);

        var before = financialRows();
        List<String> ids = personaIds();
        reset().andExpect(status().isOk());
        assertThat(financialRows()).as("A reset keeps every count, reservation and dispatch").isEqualTo(before);
        assertThat(personas().stream().map(persona -> account(owner, persona.key).getUserId()).toList())
            .as("The counts stay with the same accounts").isEqualTo(ids);
        owner.call(post(SANDBOX)).andExpect(status().isOk());
        expectUsage(first, "SANDBOX_MEMBER", "DIET", 10, 11, 10);
        for (Persona untouched : members.subList(2, members.size())) {
            expectUsage(untouched, "SANDBOX_MEMBER", "DIET", 10, 0, 10);
        }

        // One persona past the standard limit takes nothing from the others or from the real owner.
        for (Actor other : List.of(second, coach, owner, member)) {
            askAi(other).andExpect(status().isOk());
        }
        expectUsage(first, "SANDBOX_MEMBER", "DIET", 10, 11, 10);
        expectUsage(second, "SANDBOX_MEMBER", "DIET", 10, 2, 10);
        expectUsage(coach, "SANDBOX_TRAINER", "DIET", 10, 1, 10);
        expectUsage(owner, "MASTER", "DIET", 10, 1, 10);
        expectNoNumbers(member, null);
        assertThat(counted(member, "FEATURE:DIET")).isOne();
        assertThat(CreditFixture.balance(jdbc, trainer.id)).as("Only the real member's call was paid with credits")
            .isEqualTo(new CreditFixture.Balance(5, 0, 20));
        assertThat(sent).hasSize(DIET_PER_DAY + 6);
    }

    private void payForTheRealMember(int credits) throws Exception {
        connect(trainer, member);
        giveCredits(trainer, credits);
    }

    /** Neither a used-up daily total nor a used-up feature stops a persona, and leaving its trainer resets no count. */
    @Test
    void aPersonaPastTheStandardLimitsKeepsItsCountsWhenItLeavesItsTrainer() throws Exception {
        alreadyUsed(first, "ACCOUNT", 100);
        alreadyUsed(second, "FEATURE:DIET", DIET_PER_DAY);
        for (Persona persona : List.of(first, second)) {
            askAi(persona).andExpect(status().isOk());
            persona.call(delete(LINKS + "/{id}", onlyLink(persona))).andExpect(status().is2xxSuccessful());
            askAi(persona).andExpect(status().isOk());
        }
        assertThat(sent).hasSize(4);
        assertThat(counted(first, "ACCOUNT")).isEqualTo(102);
        assertThat(counted(second, "FEATURE:DIET")).isEqualTo(DIET_PER_DAY + 2);
        askAi(coach).andExpect(status().isOk());
    }

    /** The real member keeps the limit that simultaneous calls must not break. */
    @Test
    void simultaneousCallsAreCountedForTheirOwnPersonaAndNeverTakeARealMemberPastTheLimit() throws Exception {
        payForTheRealMember(1000);
        List<Actor> everyone = List.of(owner, coach, first, second, member);
        int each = DIET_PER_DAY + 4;
        List<Callable<Integer>> calls = IntStream.range(0, each * everyone.size()).<Callable<Integer>>mapToObj(call ->
            () -> askAi(everyone.get(call % everyone.size())).andReturn().getResponse().getStatus()).toList();
        int[] accepted = new int[everyone.size()];
        try (var pool = Executors.newFixedThreadPool(8)) {
            var answers = pool.invokeAll(calls, 60, TimeUnit.SECONDS);
            for (int call = 0; call < answers.size(); call++) {
                int answer = answers.get(call).get();
                if (answer == 200) accepted[call % everyone.size()]++;
                if (everyone.get(call % everyone.size()) != member) {
                    assertThat(answer).as("The owner and the personas have no own limit").isNotEqualTo(429);
                }
            }
        }
        assertThat(sent).hasSize(IntStream.of(accepted).sum());
        for (int person = 0; person < accepted.length; person++) {
            Actor actor = everyone.get(person);
            assertThat(accepted[person]).isPositive();
            // A call can be counted and then refused for another reason, but it is never sent without being counted.
            assertThat(counted(actor, "FEATURE:DIET"))
                .isBetween(accepted[person], actor == member ? DIET_PER_DAY : each);
        }
        long spent = 20L * accepted[everyone.indexOf(member)];
        assertThat(CreditFixture.balance(jdbc, trainer.id)).as("One price for each answered call and nothing else")
            .isEqualTo(new CreditFixture.Balance(1000 - spent, 0, spent));
    }

    /** The report hides groups of fewer than ten people. One owner must not look like a group of twelve. */
    @Test
    void qualityStatisticsCountTheOwnerAsOnePersonAndSkipSyntheticCorrections() throws Exception {
        payForTheRealMember(20);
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
