package com.fitcore.api.acceptance;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Separate signed requests and committed database transactions from both threads. */
class TrainerCapacityAcceptanceTest extends TrainerApprovalSupport {
    @Test
    void membershipRequiresServiceConsentAndDoesNotConsumeTheCodeWhenMissing() throws Exception {
        var code = body(trainer.call(post(MEMBERS + "/code")).andExpect(status().isOk())).required("code");
        var payload = json.createObjectNode();
        payload.set("code", code);
        member.call(submit(MEMBERS + "/applications", payload)).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TRAINER_SERVICE_CONSENT_REQUIRED"));
        agreeToService(member);
        member.call(submit(MEMBERS + "/applications", payload)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PENDING"));
        expectCapacity(10, 0);
    }

    @Test
    void withdrawingServiceCancelsPendingAndActiveRelationshipsEvenAfterReconsent() throws Exception {
        connect(trainer, member);
        String request = applyForMembership(otherTrainer, member);
        member.call(delete("/api/trainer/privacy/consents/SERVICE")).andExpect(status().isOk());
        agreeToService(member);
        member.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        trainer.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        assertThat(approve(otherTrainer, request).andReturn().getResponse().getStatus()).isIn(404, 409);
        expectCapacity(10, 0);
        // Nobody pays for the member's AI any more, but recording by hand needs no trainer.
        member.call(get("/api/trainer/ai-budget/me")).andExpect(status().isOk())
            .andExpect(jsonPath("$.approved").value(false)).andExpect(jsonPath("$.limits").isEmpty());
        finishWorkout(member, playerPayload(member, saveRoutine(member)));
    }

    private void expectCapacity(int max, int active) throws Exception {
        for (var view : List.of(owner.call(get(CAPACITY, trainer.id)), trainer.call(get(MEMBERS + "/capacity")))) {
            view.andExpect(status().isOk()).andExpect(jsonPath("$.maxMembers").value(max))
                .andExpect(jsonPath("$.activeCount").value(active))
                .andExpect(jsonPath("$.remaining").value(max - active));
        }
    }

    @Test
    void twoApplicantsCompeteForOneSeatAndOnlyTheSuccessfulLinkCanReleaseIt() throws Exception {
        expectCapacity(10, 0);
        owner.call(put(CAPACITY, trainer.id).contentType(MediaType.APPLICATION_JSON)
            .content("{\"maxMembers\":1}")).andExpect(status().isOk());
        String a = applyForMembership(trainer, member);
        String b = applyForMembership(trainer, otherMember);
        int denied = approve(otherTrainer, a).andReturn().getResponse().getStatus();
        assertThat(denied).isIn(403, 404);
        expectCapacity(1, 0);

        var barrier = new CyclicBarrier(2);
        int first;
        int second;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var results = List.of(a, b).stream().map(id -> workers.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return approve(trainer, id).andReturn().getResponse().getStatus();
            })).toList();
            first = results.get(0).get(15, TimeUnit.SECONDS);
            second = results.get(1).get(15, TimeUnit.SECONDS);
        }
        assertThat(List.of(first, second)).containsExactlyInAnyOrder(200, 409);
        expectCapacity(1, 1);
        Actor winner = first == 200 ? member : otherMember;
        Actor waiting = first == 200 ? otherMember : member;
        var links = body(winner.call(get(LINKS)).andExpect(status().isOk()));
        assertThat(links.size()).isOne();
        String linkId = links.get(0).required("linkId").asText();
        assertThat(approveLink(trainer, first == 200 ? a : b)).isEqualTo(linkId);
        assertThat(body(waiting.call(get(LINKS)).andExpect(status().isOk())).size()).isZero();
        int forbidden = waiting.call(delete(LINKS + "/{id}", linkId)).andReturn().getResponse().getStatus();
        assertThat(forbidden).isIn(403, 404);
        expectCapacity(1, 1);
        winner.call(delete(LINKS + "/{id}", linkId)).andExpect(status().isNoContent());
        expectCapacity(1, 0);
        assertThat(approveLink(trainer, first == 200 ? b : a)).isNotEqualTo(linkId);
        expectCapacity(1, 1);
    }

    @Test
    void invalidReductionCannotSilentlyDisconnectEitherActiveMember() throws Exception {
        String a = connect(trainer, member);
        String b = connect(trainer, otherMember);
        expectCapacity(10, 2);
        int denied = owner.call(put(CAPACITY, trainer.id).contentType(MediaType.APPLICATION_JSON)
            .content("{\"maxMembers\":1}")).andReturn().getResponse().getStatus();
        assertThat(denied).isIn(400, 409);
        expectCapacity(10, 2);
        member.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$[0].linkId").value(a));
        otherMember.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$[0].linkId").value(b));
    }
}
