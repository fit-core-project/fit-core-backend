package com.fitcore.api.acceptance;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Bind the V14 test-only OAuth identity and approval flow in a concrete subclass. */
abstract class TrainerInvitationAcceptance extends TrainerJourneySupport {
    static final String ME = "/api/trainer/me";
    static final String INVITES = "/api/trainer/invites";
    static final String LINKS = "/api/trainer/links";

    static final String H2_SUBJECT = "synthetic-acceptance-operator";

    @Override
    Actor registerOperator() {
        return socialAccounts.findByProviderAndProviderId("google", H2_SUBJECT)
            .map(account -> new Actor(account.getUser()))
            .orElseGet(() -> register("operator", H2_SUBJECT));
    }

    abstract String noticeVersion();

    private void applyAndApprove(Actor applicant) throws Exception {
        var request = json.createObjectNode().put("displayName", "코치" + applicant.id.substring(0, 8))
            .put("noticeVersion", noticeVersion()).put("confirmed", true);
        var pending = body(applicant.call(submit("/api/trainer-applications", request))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING")));
        expectRole(applicant, "MEMBER").andExpect(jsonPath("$.applicationStatus").value("PENDING"));
        applicant.call(get(INVITES)).andExpect(status().isForbidden());
        String approval = "/api/admin/trainer-applications/" + pending.required("applicationId").asText() + "/approve";
        var decision = json.createObjectNode().put("reasonCode", "OWNER_REQUEST");
        applicant.call(submit(approval, decision)).andExpect(status().isForbidden());
        owner.call(submit(approval, decision)).andExpect(status().isOk());
    }

    @BeforeEach
    void verifyRoles() throws Exception {
        expectRole(owner, "ADMIN");
        expectRole(member, "MEMBER");
        expectRole(otherMember, "MEMBER");
        for (Actor applicant : List.of(trainer, otherTrainer)) {
            expectRole(applicant, "MEMBER");
            applyAndApprove(applicant);
            expectRole(applicant, "TRAINER").andExpect(jsonPath("$.applicationStatus").value("APPROVED"));
        }
    }

    ResultActions expectRole(Actor actor, String role) throws Exception {
        return actor.call(get(ME)).andExpect(status().isOk()).andExpect(jsonPath("$.role").value(role));
    }

    MockHttpServletRequestBuilder submit(String url, ObjectNode payload) {
        return post(url).contentType(MediaType.APPLICATION_JSON).content(payload.toString());
    }

    private MockHttpServletRequestBuilder issue(String finalId) {
        return submit(INVITES, json.createObjectNode().put("routineFinalId", finalId));
    }

    private MockHttpServletRequestBuilder preview(JsonNode invitation) {
        return submit(INVITES + "/preview", json.createObjectNode().set("code", invitation.required("code")));
    }

    private MockHttpServletRequestBuilder accept(JsonNode invitation, boolean confirmed) {
        return submit(INVITES + "/accept", json.createObjectNode().put("confirmed", confirmed)
            .put("inviteId", invitation.required("inviteId").asText()).set("code", invitation.required("code")));
    }

    JsonNode issueOwnInvite(String original) throws Exception {
        var invite = body(trainer.call(issue(original)).andExpect(status().is2xxSuccessful())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store"))));
        String inviteId = invite.required("inviteId").asText();
        assertThat(inviteId).isNotBlank();
        assertThat(invite.required("code").isTextual()).isTrue();
        assertThat(invite.required("code").asText().isBlank()).isFalse();
        assertThat(Instant.parse(invite.required("expiresAt").asText())).isAfter(Instant.now());
        var list = body(trainer.call(get(INVITES)).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
            .andExpect(jsonPath("$[0].inviteId").value(inviteId))
            .andExpect(jsonPath("$[0].status").value("ACTIVE")));
        assertThat(list.toString().contains(invite.required("code").asText())).isFalse();
        return invite;
    }

    private void expectLinks(Actor actor, String... expected) throws Exception {
        JsonNode links = body(actor.call(get(LINKS)).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store"))));
        assertThat(links.isArray()).isTrue();
        assertThat(links.size()).isEqualTo(expected.length);
        assertThat(links.findValuesAsText("linkId")).containsExactlyInAnyOrder(expected);
    }

    private void expectNoImport(Actor actor) throws Exception {
        expectLinks(actor);
        actor.call(get("/api/routines/finals")).andExpect(status().isOk())
            .andExpect(jsonPath("$.content").isEmpty());
    }

    @Test
    void explicitImportCreatesPlayablePrivateCopyThatSurvivesDisconnect() throws Exception {
        var original = saveRoutine(trainer);
        var draft = body(trainer.call(get(FINAL, original)).andExpect(status().isOk()))
            .required("routineDraftId").asText();
        var invite = issueOwnInvite(original);
        var preview = body(member.call(preview(invite)).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
            .andExpect(jsonPath("$.inviteId").value(invite.required("inviteId").asText()))
            .andExpect(jsonPath("$.trainerAlias").isNotEmpty())
            .andExpect(jsonPath("$.routineBlocks[0].exerciseId").value("47"))
            .andExpect(jsonPath("$.routineBlocks[0].prescription[0].setIndex").value(1))
            .andExpect(jsonPath("$.routineBlocks[0].prescription[0].targetReps").value(8))
            .andExpect(jsonPath("$.routineBlocks[0].prescription[1].targetReps").value(6)));
        assertThat(preview.toString().contains(invite.required("code").asText())).isFalse();
        assertThat(preview.toString()).doesNotContain(PRIVATE_NOTE, "Training A", original, draft, trainer.id, "@fitcore.test");
        member.call(accept(invite, false)).andExpect(status().isBadRequest());
        expectNoImport(member);

        var accepted = body(member.call(accept(invite, true)).andExpect(status().is2xxSuccessful()));
        String linkId = accepted.required("linkId").asText();
        assertThat(linkId).isNotBlank();
        JsonNode copy = accepted.required("routine");
        String finalId = copy.required("routineFinalId").asText();
        assertThat(finalId).isNotBlank().isNotEqualTo(original);
        assertThat(copy.required("routineDraftId").asText()).isNotBlank().isNotEqualTo(draft);
        assertThat(copy.required("userId").asText()).isEqualTo(member.id);
        assertThat(accepted.toString().contains(invite.required("code").asText())).isFalse();
        assertThat(copy.toString()).doesNotContain(PRIVATE_NOTE, original, draft, trainer.id, "@fitcore.test");
        int replay = member.call(accept(invite, true)).andReturn().getResponse().getStatus();
        assertThat(replay).isIn(200, 404);
        member.call(get("/api/routines/finals")).andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.content[0].routineFinalId").value(finalId));
        expectLinks(member, linkId);
        expectLinks(trainer, linkId);
        expectLinks(otherTrainer);
        otherMember.call(accept(invite, true)).andExpect(status().isNotFound());
        expectNoImport(otherMember);
        member.call(get(FINAL, original)).andExpect(status().isForbidden());
        String sessionId = finishWorkout(member, playerPayload(member, finalId));
        for (Actor outsider : List.of(owner, trainer, otherTrainer, otherMember)) {
            outsider.call(get(FINAL, finalId)).andExpect(status().isForbidden());
            outsider.call(get(WORKOUT, sessionId)).andExpect(status().isNotFound());
        }

        member.call(delete(LINKS + "/{id}", linkId)).andExpect(status().isNoContent());
        expectLinks(member);
        expectLinks(trainer);
        member.call(preview(invite)).andExpect(status().isNotFound());
        trainer.call(get(WORKOUT, sessionId)).andExpect(status().isNotFound());
        member.call(get(WORKOUT, sessionId)).andExpect(status().isOk());
        playerPayload(member, finalId);
    }

    @Test
    void revocationBetweenPreviewAndConfirmationBlocksTheSameSignedInMember() throws Exception {
        var original = saveRoutine(trainer);
        member.call(issue(original)).andExpect(status().isForbidden());
        int denied = otherTrainer.call(issue(original)).andReturn().getResponse().getStatus();
        assertThat(denied).isIn(403, 404);
        var invite = issueOwnInvite(original);
        mvc.perform(preview(invite)).andExpect(status().isUnauthorized());
        member.call(preview(invite)).andExpect(status().isOk());
        trainer.call(delete(INVITES + "/{id}", invite.required("inviteId").asText()))
            .andExpect(status().isNoContent());
        member.call(accept(invite, true)).andExpect(status().isNotFound());
        otherMember.call(preview(invite)).andExpect(status().isNotFound());
        expectNoImport(member);
        expectNoImport(otherMember);
        expectLinks(trainer);
    }
}
