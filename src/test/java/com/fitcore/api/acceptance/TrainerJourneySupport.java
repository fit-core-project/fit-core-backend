package com.fitcore.api.acceptance;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real filter chain and committed H2 writes. No mocked principal or client-supplied role. */
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
abstract class TrainerJourneySupport {
    static final String PRIVATE_NOTE = "private-marker-acceptance";
    static final String FINAL = "/api/routines/finals/{id}";
    static final String WORKOUT = "/api/workouts/{id}";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TokenProvider tokens;
    @Autowired UserRepository users;
    @Autowired SocialAccountRepository socialAccounts;

    Actor owner;
    Actor trainer;
    Actor otherTrainer;
    Actor member;
    Actor otherMember;

    @BeforeEach
    void createIndependentAccounts() {
        // These names describe intended journeys, not privileges. All begin as ordinary users.
        owner = registerOperator();
        trainer = register("trainer-a");
        otherTrainer = register("trainer-b");
        member = register("member-a");
        otherMember = register("member-b");
    }

    Actor registerOperator() {
        return register("operator");
    }

    private Actor register(String label) {
        return register(label, "synthetic-" + UUID.randomUUID());
    }

    Actor register(String label, String subject) {
        var user = users.saveAndFlush(UserProfileEntity.builder()
            .email(subject + "@fitcore.test").nickname(label + "-" + UUID.randomUUID().toString().substring(0, 8)).build());
        var account = socialAccounts.saveAndFlush(SocialAccountEntity.builder()
            .user(user).provider("google").providerId(subject).build());
        return new Actor(user, account.getId());
    }

    final class Actor {
        final String id;
        private final String bearer;

        Actor(UserProfileEntity user, String socialId) {
            this.id = user.getUserId();
            var principal = new PrincipalDetails(user, null, socialId);
            var login = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
            bearer = "Bearer " + tokens.createToken(login, null);
        }

        ResultActions call(AbstractMockHttpServletRequestBuilder<?> request) throws Exception {
            return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer).accept(MediaType.APPLICATION_JSON));
        }
    }

    JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    String saveRoutine(Actor author) throws Exception {
        var draft = body(author.call(post("/api/routines/drafts/manual").contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"Training A\"}")).andExpect(status().isOk()));
        String draftId = draft.required("routineDraftId").asText();
        return finalizeRoutine(author, draftId);
    }

    String finalizeRoutine(Actor author, String draftId) throws Exception {
        var saved = body(author.call(post("/api/routines/drafts/{id}/finalize", draftId)
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"targetWorkoutDate":"%s","acceptedWithoutEdits":false,"userEditSummary":["%s"],
                 "finalRoutinePayload":{"routineBlocks":[{
                    "order":1,"exerciseId":"47","exerciseName":"푸시업","primaryMuscles":["chest"],
                    "equipmentType":"BODYWEIGHT","defaultRestSec":75,"exerciseRationale":"%s",
                    "substitutionCandidates":[],"prescription":[
                    {"setIndex":1,"setType":"working","targetReps":8,"targetRir":2,"targetRestSec":75},
                    {"setIndex":2,"setType":"working","targetReps":6,"targetRir":2,"targetRestSec":75}
                 ]}]}}
                """.formatted(today(), PRIVATE_NOTE, PRIVATE_NOTE))).andExpect(status().isOk()));
        assertThat(saved.required("userId").asText()).isEqualTo(author.id);
        return saved.required("routineFinalId").asText();
    }

    static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Seoul"));
    }

    /** Build the workout from the retrieved saved routine, not a copy of the input fixture. */
    ObjectNode playerPayload(Actor player, String finalId) throws Exception {
        JsonNode routine = body(player.call(get(FINAL, finalId)).andExpect(status().isOk()));
        assertThat(routine.required("userId").asText()).isEqualTo(player.id);
        var blocks = routine.required("finalRoutinePayload").required("routineBlocks");
        assertThat(blocks.size()).isOne();
        ObjectNode payload = json.createObjectNode().put("workoutDate", today().toString())
            .put("sourceRoutineFinalId", finalId).put("sessionNote", PRIVATE_NOTE);
        var sets = payload.putArray("sets");
        for (JsonNode block : blocks) {
            for (JsonNode set : block.required("prescription")) {
                sets.addObject().put("exerciseOrder", block.required("order").asInt())
                    .put("exerciseId", block.required("exerciseId").asText())
                    .put("exerciseNameSnapshot", block.required("exerciseName").asText())
                    .put("setIndex", set.required("setIndex").asInt())
                    .put("reps", set.required("targetReps").asInt())
                    .put("setNote", PRIVATE_NOTE);
            }
        }
        assertThat(sets.size()).isEqualTo(2);
        return payload;
    }

    String finishWorkout(Actor player, ObjectNode payload) throws Exception {
        var workout = body(player.call(post("/api/workouts").contentType(MediaType.APPLICATION_JSON)
            .content(payload.toString())).andExpect(status().isCreated())
            .andExpect(jsonPath("$.sourceRoutineFinalId").value(payload.required("sourceRoutineFinalId").asText()))
            .andExpect(jsonPath("$.userId").value(player.id))
            .andExpect(jsonPath("$.sets[0].exerciseId").value("47"))
            .andExpect(jsonPath("$.sets[0].setIndex").value(1))
            .andExpect(jsonPath("$.sets[0].reps").value(8))
            .andExpect(jsonPath("$.sets[1].setIndex").value(2))
            .andExpect(jsonPath("$.sets[1].reps").value(6)));
        return workout.required("id").asText();
    }

}
