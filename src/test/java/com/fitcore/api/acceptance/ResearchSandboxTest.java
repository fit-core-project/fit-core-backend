package com.fitcore.api.acceptance;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The eleven synthetic accounts stay outside research, and the owner gets no way in through being the owner. */
class ResearchSandboxTest extends SandboxJourneySupport {
    private static final String RESEARCH = "/api/v1/research";
    private static final String AGREE = "{\"version\":\"2026-12-29.1\",\"confirmed\":true}";

    @Test
    void sandboxAccountsCannotReachResearchAndAResetIsUnaffected() throws Exception {
        List<String> before = personaIds();
        assertThat(before).hasSize(11);

        for (Persona persona : personas()) {
            for (String path : List.of("/consents", "/reports", "/reports/export", "/dictionary")) {
                persona.call(get(RESEARCH + path)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
            }
            persona.call(put(RESEARCH + "/consents/TRAINING").contentType(MediaType.APPLICATION_JSON).content(AGREE))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
            persona.call(delete(RESEARCH + "/consents/TRAINING")).andExpect(status().isForbidden());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM research_consents", Integer.class)).isZero();

        reset().andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));
        assertThat(personaIds()).isEqualTo(before);
    }

    @Test
    void theOwnerHasNoBypassAndCannotOptIn() throws Exception {
        for (String path : List.of("/reports", "/reports/export", "/dictionary")) {
            owner.call(get(RESEARCH + path)).andExpect(status().isForbidden());
        }
        owner.call(get(RESEARCH + "/consents")).andExpect(status().isOk())
            .andExpect(jsonPath("$.consents[0].available").value(false));
        owner.call(put(RESEARCH + "/consents/TRAINING").contentType(MediaType.APPLICATION_JSON).content(AGREE))
            .andExpect(status().isForbidden());
    }
}
