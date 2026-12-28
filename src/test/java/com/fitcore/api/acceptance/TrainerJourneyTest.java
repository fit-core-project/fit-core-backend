package com.fitcore.api.acceptance;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TrainerJourneyTest extends TrainerJourneySupport {
    @Test
    void signedIdentitiesCannotStartAnotherPersonsSavedRoutineOrReadTheirCompletedWorkout() throws Exception {
        String original = saveRoutine(trainer);
        var payload = playerPayload(trainer, original);
        String session = finishWorkout(trainer, payload);
        trainer.call(get(WORKOUT, session)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sessionNote").value(PRIVATE_NOTE));
        for (Actor outsider : List.of(owner, otherTrainer, member, otherMember)) {
            outsider.call(get("/api/profile/me")).andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(outsider.id));
            outsider.call(get(FINAL, original)).andExpect(status().isForbidden());
            outsider.call(post("/api/workouts").contentType(MediaType.APPLICATION_JSON)
                .content(payload.toString())).andExpect(status().isForbidden());
            outsider.call(get(WORKOUT, session)).andExpect(status().isNotFound());
            outsider.call(get("/api/workouts/recent")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty());
        }
    }
}
