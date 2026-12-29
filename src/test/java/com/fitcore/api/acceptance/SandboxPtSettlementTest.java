package com.fitcore.api.acceptance;

import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Settling a disconnected link inside the owner sandbox, and that nothing crosses between it and real accounts. */
@TestPropertySource(properties = {
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    // MariaDB's default. It exposes a check that re-reads a stale snapshot after waiting for a lock.
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
class SandboxPtSettlementTest extends SandboxJourneySupport {
    private static final String LIST = LINKS + "/pt-settlements";
    private static final String ONE = LINKS + "/{linkId}/pt-settlement";

    /** V38 adds this column. Until it is merged the test adds the same one; afterwards this does nothing. */
    @BeforeEach
    void addPausedAt() {
        jdbc.execute("ALTER TABLE trainer_links ADD COLUMN IF NOT EXISTS paused_at TIMESTAMP(6)");
    }

    @Test
    void aSandboxLinkIsSettledOnlyByItsOwnPersonas() throws Exception {
        String link = onlyLink(first);
        String lesson = endedLesson(link, coach, first);
        first.call(delete(LINKS + "/" + link)).andExpect(status().isNoContent());

        for (Actor outsider : List.of(second, trainer, member, owner)) {
            outsider.call(get(ONE, link)).andExpect(status().isNotFound());
            outsider.call(get(ONE + "/lessons", link)).andExpect(status().isNotFound());
            outsider.call(settle(link, lesson)).andExpect(status().isNotFound());
            outsider.call(get(LIST)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        }
        for (Persona persona : List.of(coach, first)) {
            persona.callWithOwnToken(get(ONE, link)).andExpect(status().isUnauthorized());
            persona.callWithOwnToken(settle(link, lesson)).andExpect(status().isUnauthorized());
        }
        mvc.perform(get(ONE, link)).andExpect(status().isUnauthorized());

        first.call(get(ONE, link)).andExpect(status().isOk()).andExpect(jsonPath("$.unprocessed[0].id").value(lesson));
        first.call(settle(link, lesson)).andExpect(status().isForbidden());
        coach.call(settle(link, lesson)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.completed").value(1)).andExpect(jsonPath("$.unprocessedCount").value(0));
        coach.call(settle(link, lesson)).andExpect(status().isConflict());

        reset().andExpect(status().isOk());
        coach.call(get(ONE, link)).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?",
            Integer.class, link)).isZero();
    }

    @Test
    void aRealLinkIsNeverVisibleFromTheSandbox() throws Exception {
        String link = connect(trainer, member);
        String lesson = endedLesson(link, trainer, member);
        member.call(delete(LINKS + "/" + link)).andExpect(status().isNoContent());

        for (Persona persona : List.of(coach, first)) {
            persona.call(get(ONE, link)).andExpect(status().isNotFound());
            persona.call(settle(link, lesson)).andExpect(status().isNotFound());
            persona.call(get(LIST)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        }
        trainer.call(settle(link, lesson)).andExpect(status().isOk()).andExpect(jsonPath("$.completed").value(1));
    }

    /** The calendar takes only future lessons, so a finished one is stored directly. */
    private String endedLesson(String link, Actor lessonTrainer, Actor lessonMember) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                + " appointment_date, start_time, end_time, status, version, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', 2, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            id, link, lessonTrainer.id, lessonMember.id, today().minusDays(1), LocalTime.of(10, 0), LocalTime.of(11, 0));
        return id;
    }

    private MockHttpServletRequestBuilder settle(String link, String lesson) {
        return submit(LINKS + "/" + link + "/pt-settlement/lessons/" + lesson + "/outcome", json.createObjectNode()
            .put("version", 0).put("requestId", UUID.randomUUID().toString()).put("appointmentVersion", 2)
            .put("outcome", "COMPLETED"));
    }
}
