package com.fitcore.api.acceptance;

import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Pause, resume and end between the eleven synthetic accounts of one owner, driven through the owner's login. */
class OwnerSandboxRelationshipTest extends SandboxJourneySupport {
    private static final String RELATIONSHIPS = "/api/trainer/relationships";

    @Test
    void theOwnersSyntheticAccountsPauseAndResumeAndNobodyElseCan() throws Exception {
        String link = onlyLink(first);
        first.call(get(RELATIONSHIPS)).andExpect(status().isOk()).andExpect(jsonPath("$.role").value("MEMBER"))
            .andExpect(jsonPath("$.relationships.length()").value(1))
            .andExpect(jsonPath("$.relationships[0].linkId").value(link))
            .andExpect(jsonPath("$.relationships[0].duplicate").value(false));
        coach.call(get(RELATIONSHIPS)).andExpect(jsonPath("$.relationships.length()").value(10));

        // Without the header the owner is an administrator, and a real person is a stranger to this link.
        owner.call(post(RELATIONSHIPS + "/{id}/pause", link)).andExpect(status().isForbidden());
        for (Actor stranger : new Actor[] {second, member, trainer}) {
            stranger.call(post(RELATIONSHIPS + "/{id}/pause", link)).andExpect(status().isNotFound());
        }

        coach.call(post(RELATIONSHIPS + "/{id}/pause", link)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PAUSED"));
        first.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
        coach.call(get(MEMBERS + "/capacity")).andExpect(jsonPath("$.activeCount").value(9))
            .andExpect(jsonPath("$.remaining").value(1));
        first.call(post(RELATIONSHIPS + "/{id}/resume", link).contentType(MediaType.APPLICATION_JSON)
            .content("{\"confirmed\":true,\"noticeVersion\":\"%s\"}".formatted(ConsentPurpose.SERVICE.version())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        first.call(get(LINKS)).andExpect(jsonPath("$[0].linkId").value(link));
        coach.call(get(MEMBERS + "/capacity")).andExpect(jsonPath("$.activeCount").value(10));
    }

    /** The eleven accounts stay the same, whatever was paused or ended before. */
    @Test
    void openingTheSandboxAgainChangesNothingAndAResetConnectsEveryoneAgain() throws Exception {
        String paused = onlyLink(first);
        String ended = onlyLink(second);
        first.call(post(RELATIONSHIPS + "/{id}/pause", paused)).andExpect(status().isOk());
        second.call(post(RELATIONSHIPS + "/{id}/end", ended)).andExpect(status().isOk());
        var accounts = personaIds();
        var before = allRows();
        owner.call(post(SANDBOX)).andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));
        assertThat(allRows()).isEqualTo(before);

        reset().andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));

        assertThat(personaIds()).isEqualTo(accounts);
        coach.call(get(LINKS)).andExpect(jsonPath("$.length()").value(10));
        coach.call(get(MEMBERS + "/capacity")).andExpect(jsonPath("$.activeCount").value(10));
        assertThat(onlyLink(first)).isNotEqualTo(paused);
        first.call(get(RELATIONSHIPS)).andExpect(jsonPath("$.relationships.length()").value(1))
            .andExpect(jsonPath("$.relationships[0].status").value("ACTIVE"));
    }
}
