package com.fitcore.api.acceptance;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrainerInvitationAcceptance extends TrainerApprovalSupport {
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
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store"))));
        assertThat(list).anyMatch(row -> inviteId.equals(row.path("inviteId").asText())
            && "ACTIVE".equals(row.path("status").asText()));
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

    private void expectNoImport(Actor actor, String... links) throws Exception {
        expectLinks(actor, links);
        actor.call(get("/api/routines/finals")).andExpect(status().isOk())
            .andExpect(jsonPath("$.content").isEmpty());
    }

    @Test
    void explicitImportCreatesPlayablePrivateCopyThatSurvivesDisconnect() throws Exception {
        var original = saveRoutine(trainer);
        var draft = body(trainer.call(get(FINAL, original)).andExpect(status().isOk()))
            .required("routineDraftId").asText();
        var invite = issueOwnInvite(original);
        String pending = applyForMembership(trainer, member);
        member.call(preview(invite)).andExpect(status().isForbidden());
        member.call(accept(invite, true)).andExpect(status().isForbidden());
        expectNoImport(member);
        String approvedLink = approveLink(trainer, pending);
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
        expectNoImport(member, approvedLink);

        var accepted = body(member.call(accept(invite, true)).andExpect(status().is2xxSuccessful()));
        String linkId = accepted.required("linkId").asText();
        assertThat(linkId).isEqualTo(approvedLink);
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
        assertThat(otherMember.call(accept(invite, true)).andReturn().getResponse().getStatus()).isIn(403, 404);
        expectNoImport(otherMember);
        member.call(get(FINAL, original)).andExpect(status().isForbidden());
        String sessionId = finishWorkout(member, playerPayload(member, finalId));
        for (Actor outsider : List.of(owner, trainer, otherTrainer, otherMember)) {
            outsider.call(get(FINAL, finalId)).andExpect(status().isForbidden());
            outsider.call(get(WORKOUT, sessionId)).andExpect(status().isNotFound());
        }

        var unused = issueOwnInvite(saveRoutine(trainer));
        member.call(delete(LINKS + "/{id}", linkId)).andExpect(status().isNoContent());
        expectLinks(member);
        expectLinks(trainer);
        member.call(preview(unused)).andExpect(status().isForbidden());
        member.call(accept(unused, true)).andExpect(status().isForbidden());
        assertThat(member.call(accept(invite, true)).andReturn().getResponse().getStatus()).isIn(403, 404);
        expectLinks(member);
        trainer.call(get(WORKOUT, sessionId)).andExpect(status().isNotFound());
        member.call(get(WORKOUT, sessionId)).andExpect(status().isOk());
        playerPayload(member, finalId);
    }

    @Test
    void multipleCopiesConsumeOnlyOneMemberSeat() throws Exception {
        String link = connect(trainer, member);
        for (int i = 0; i < 2; i++) {
            var invite = issueOwnInvite(saveRoutine(trainer));
            member.call(preview(invite)).andExpect(status().isOk());
            member.call(accept(invite, true)).andExpect(status().is2xxSuccessful())
                .andExpect(jsonPath("$.linkId").value(link));
        }
        member.call(get("/api/routines/finals")).andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(2));
        trainer.call(get(MEMBERS + "/capacity")).andExpect(status().isOk())
            .andExpect(jsonPath("$.activeCount").value(1));
    }

    @Test
    void revocationBetweenPreviewAndConfirmationBlocksTheSameSignedInMember() throws Exception {
        var original = saveRoutine(trainer);
        member.call(issue(original)).andExpect(status().isForbidden());
        int denied = otherTrainer.call(issue(original)).andReturn().getResponse().getStatus();
        assertThat(denied).isIn(403, 404);
        var invite = issueOwnInvite(original);
        String link = connect(trainer, member);
        mvc.perform(preview(invite)).andExpect(status().isUnauthorized());
        member.call(preview(invite)).andExpect(status().isOk());
        trainer.call(delete(INVITES + "/{id}", invite.required("inviteId").asText()))
            .andExpect(status().isNoContent());
        member.call(accept(invite, true)).andExpect(status().isNotFound());
        otherMember.call(preview(invite)).andExpect(status().isNotFound());
        expectNoImport(member, link);
        expectNoImport(otherMember);
        expectLinks(trainer, link);
    }

    private static final String SHARES = "/api/trainer/shares";
    private static final String CONSENT = "/api/trainer/privacy/consents/{purpose}";

    private void agree(String purpose) throws Exception {
        var states = body(member.call(get("/api/trainer/privacy/consents")).andExpect(status().isOk()))
            .required("consents");
        for (var state : states) {
            if (state.required("purpose").asText().equals(purpose)) {
                member.call(put(CONSENT, purpose).contentType(MediaType.APPLICATION_JSON).content(
                    json.createObjectNode().put("confirmed", true).set("version", state.required("version")).toString()))
                    .andExpect(status().isOk());
                return;
            }
        }
        throw new AssertionError("Missing " + purpose + " notice");
    }

    @Test
    void sensitiveReconsentWithoutAnInterveningReadMustNeverReopenAnOldSharedWorkout() throws Exception {
        String link = connect(trainer, member);
        String workout = finishWorkout(member, playerPayload(member, saveRoutine(member)));
        String consentPath = SHARES + "/links/" + link + "/consent";
        var initial = body(member.call(get(consentPath)).andExpect(status().isOk())
            .andExpect(jsonPath("$.granted").value(false))
            .andExpect(jsonPath("$.sensitiveAllowed").value(false)));
        agree("SENSITIVE");
        member.call(put(consentPath).contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
            .put("confirmed", true).set("noticeVersion", initial.required("noticeVersion")).toString()))
            .andExpect(status().isOk());
        var item = json.createObjectNode().put("linkId", link).put("itemType", "WORKOUT").put("itemId", workout);
        var data = body(member.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        assertThat(data.toString()).doesNotContain(PRIVATE_NOTE);
        item.put("confirmed", true);
        item.set("noticeVersion", data.required("noticeVersion"));
        item.set("previewHash", data.required("previewHash"));
        var shared = body(member.call(submit(SHARES, item)).andExpect(status().isOk()));
        String detail = SHARES + "/received/" + link + "/" + shared.required("shareId").asText();
        var read = body(trainer.call(get(detail)).andExpect(status().isOk()));
        assertThat(read.required("content")).isEqualTo(data.required("content"));
        assertThat(read.toString()).doesNotContain(PRIVATE_NOTE, member.id, workout, "@fitcore.test");
        for (Actor outsider : List.of(otherTrainer, otherMember, owner)) {
            assertThat(outsider.call(get(detail)).andReturn().getResponse().getStatus()).isIn(403, 404);
        }

        member.call(delete(CONSENT, "SENSITIVE")).andExpect(status().isOk());
        agree("SENSITIVE");
        trainer.call(get(detail)).andExpect(status().isNotFound());
        member.call(get(consentPath)).andExpect(status().isOk()).andExpect(jsonPath("$.granted").value(false));
        member.call(get(WORKOUT, workout)).andExpect(status().isOk());
    }
}
