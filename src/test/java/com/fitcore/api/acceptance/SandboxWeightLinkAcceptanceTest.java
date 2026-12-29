package com.fitcore.api.acceptance;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The sandbox trainer and members on the weight routes with only the link id their screens receive. Real accounts and
 * the owner stay outside, whichever id they try.
 */
class SandboxWeightLinkAcceptanceTest extends SandboxPaidSupport {
    private static final String WEIGHT = "/api/weight";
    private static final String SHARING = WEIGHT + "/sharing";
    private static final String OF_MEMBER = WEIGHT + "/members/{linkId}";
    private static final String PRESCRIPTION = OF_MEMBER + "/prescriptions/47";
    private static final String SHARES = "/api/trainer/shares";

    @Test
    void personasReachEachOtherByTheLinkIdOnTheirScreensAndNobodyElseDoes() throws Exception {
        String link = listedLink(first);
        String secondLink = listedLink(second);
        JsonNode coachSees = body(coach.call(get(LINKS)).andExpect(status().isOk()));
        assertThat(coachSees.findValuesAsText("linkId")).contains(link, secondLink)
            .containsExactlyInAnyOrderElementsOf(members.stream().map(this::onlyLink).toList());
        assertThat(coachSees.toString()).doesNotContain(personaIds());

        // Connected is not enough: the workout has to be shared first, and then the member has to turn it on.
        first.call(change(allow(link), SHARING)).andExpect(status().isConflict());
        shareWorkout(first, link);
        expectClosed(coach, link, "/prescriptions", "/feedback");
        for (String wrong : List.of(secondLink, first.id)) {
            first.call(change(allow(wrong), SHARING)).andExpect(status().isNotFound());
        }
        first.call(change(allow(link), SHARING)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.trainerId").value(coach.id));

        coach.call(change(limit(), PRESCRIPTION, link)).andExpect(status().isOk());
        first.call(get(WEIGHT + "/prescriptions")).andExpect(jsonPath("$[0].maxWeightKg").value(40));
        for (String part : List.of("/equipment", "/prescriptions", "/feedback")) {
            JsonNode seen = body(coach.call(get(OF_MEMBER + part, link)).andExpect(status().isOk()));
            assertThat(seen).as(part).hasSize("/prescriptions".equals(part) ? 1 : 0);
            assertThat(seen).as(part).isEqualTo(body(coach.call(get(OF_MEMBER + part, first.id))));
        }

        for (Actor outsider : List.of(first, second, owner, member, trainer)) {
            expectClosed(outsider, link, "/equipment", "/prescriptions", "/feedback");
        }
        expectClosed(coach, secondLink, "/equipment", "/prescriptions", "/feedback");
        expectClosed(coach, connect(trainer, member), "/equipment", "/prescriptions", "/feedback");
        first.call(get(WEIGHT + "/prescriptions")).andExpect(jsonPath("$.length()").value(1));

        coach.call(delete(PRESCRIPTION, link)).andExpect(status().isNoContent());
        first.call(delete(LINKS + "/{id}", link)).andExpect(status().is2xxSuccessful());
        expectClosed(coach, link, "/equipment", "/prescriptions", "/feedback");
        first.call(change(allow(link), SHARING)).andExpect(status().isNotFound());
        assertThat(sent).as("Requests to the AI host").isEmpty();
    }

    private String listedLink(Persona persona) throws Exception {
        JsonNode links = body(persona.call(get(LINKS)).andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1)));
        assertThat(links.toString()).doesNotContain(coach.id, persona.id);
        return links.required(0).required("linkId").asText();
    }

    private ObjectNode allow(String linkId) {
        return json.createObjectNode().put("enabled", true).put("trainerId", linkId);
    }

    private ObjectNode limit() {
        return json.createObjectNode().put("maxWeightKg", 40);
    }

    private void expectClosed(Actor actor, String id, String... parts) throws Exception {
        for (String part : parts) {
            expectDenied(actor.call(get(OF_MEMBER + part, id)));
        }
        expectDenied(actor.call(change(limit().put("maxWeightKg", 99), PRESCRIPTION, id)));
        expectDenied(actor.call(delete(PRESCRIPTION, id)));
    }

    private static void expectDenied(ResultActions result) {
        assertThat(result.andReturn().getResponse().getStatus()).isIn(403, 404);
    }

    private static MockHttpServletRequestBuilder change(ObjectNode content, String url, Object... variables) {
        return put(url, variables).contentType(MediaType.APPLICATION_JSON).content(content.toString());
    }

    private void shareWorkout(Persona persona, String link) throws Exception {
        var workout = json.createObjectNode().put("workoutDate", today().minusDays(1).toString());
        workout.putArray("sets").addObject().put("exerciseOrder", 1).put("exerciseId", "47")
            .put("exerciseNameSnapshot", "synthetic").put("setIndex", 1).put("weightKg", 60).put("reps", 8);
        String workoutId = body(persona.call(submit("/api/workouts", workout)).andExpect(status().isCreated()))
            .required("id").asText();
        persona.call(change(json.createObjectNode().put("version", ConsentPurpose.SENSITIVE.version())
            .put("confirmed", true), "/api/trainer/privacy/consents/SENSITIVE")).andExpect(status().isOk());

        var item = json.createObjectNode().put("linkId", link).put("itemType", "WORKOUT").put("itemId", workoutId);
        var preview = body(persona.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        ObjectNode agreed = json.createObjectNode().put("confirmed", true);
        agreed.set("noticeVersion", preview.required("noticeVersion"));
        persona.call(change(agreed, SHARES + "/links/{id}/consent", link)).andExpect(status().isOk());
        item.setAll(agreed);
        item.set("previewHash", preview.required("previewHash"));
        persona.call(submit(SHARES, item)).andExpect(status().isOk());
    }
}
