package com.fitcore.api.acceptance;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.routine.service.RoutineContextReader;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** What really leaves for the AI host: real login, gates, ledgers, queries and converters. No request leaves this machine. */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
    "fit.trainer.cost.features.routine.model=synthetic", "fit.trainer.cost.features.routine.max-input=500",
    "fit.trainer.cost.features.routine.max-output=500", "fit.trainer.cost.features.routine.input-usd-per-million=10",
    "fit.trainer.cost.features.routine.output-usd-per-million=10"})
class RoutineContextAcceptanceTest extends SandboxPaidSupport {
    private static final String PREVIEW = "/api/ai/generate-routine";
    private static final String GENERATE = "/api/routines/generate";
    private static final String OWN = "OWN-MARKER";
    private static final String OTHER = "OTHER-MARKER";
    private static final String FORGED = "FORGED-MARKER";
    private static final String NOTE = "NOTE-MARKER";

    private static final Set<String> REQUEST_KEYS = Set.of("userId", "targetSplitLabel", "targetMuscles",
        "readinessLevel", "timeAvailableMin", "painAreas", "domsData", "equipment", "goal", "userNote",
        "preferredExerciseIds", "unpreferredExerciseIds", "routineContext");
    private static final Set<String> PROFILE_KEYS = Set.of("goal_type", "split_type", "split_label",
        "experience_level", "strength_baseline", "equipment_access", "pain_areas");
    private static final Set<String> SET_KEYS = Set.of("exercise_id", "exercise_name", "primary_muscle", "weight_kg",
        "reps", "rir", "rpe", "is_failure", "equipment_type", "movement_type");

    private static final Logger CLIENT_LOG = (Logger) LoggerFactory.getLogger("org.springframework.web.client");

    @Autowired RoutineContextReader reader;

    private Level previousLevel;

    private final List<String> wire = new CopyOnWriteArrayList<>();
    private final List<String> tokensSent = new CopyOnWriteArrayList<>();

    /** The upstream repeats the context it received, so a leak into the response or the draft would be visible. */
    @BeforeEach
    void captureTheWire() throws Exception {
        when(aiRequestFactory.createRequest(any(URI.class), any(HttpMethod.class))).thenAnswer(invocation ->
            new MockClientHttpRequest(invocation.getArgument(1, HttpMethod.class), invocation.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    String body = getBodyAsString(StandardCharsets.UTF_8);
                    sent.add(getURI().getPath());
                    wire.add(body);
                    tokensSent.add(String.valueOf(getHeaders().getFirst("X-Fitcore-Internal-Token")));
                    ObjectNode answer = (ObjectNode) json.readTree("""
                        {"routineDraftId":"synthetic","generationStatus":"success","statusReasonCode":"none",
                         "isFallback":false,"summaryTitle":"루틴","rationaleSummary":["운동"],"totalEstimatedTime":20,
                         "warnings":[],"routineBlocks":[{"order":1,"exerciseId":"47","exerciseName":"푸시업",
                         "primaryMuscles":["chest"],"equipmentType":"BODYWEIGHT","defaultRestSec":90,
                         "exerciseRationale":"운동","substitutionCandidates":[],"prescription":[{"setIndex":1,
                         "setType":"working","targetReps":10,"targetWeightKg":null,"targetRir":2,"targetRestSec":90}]}]}
                        """);
                    answer.set("routineContext", json.readTree(body).path("routineContext"));
                    var response = new MockClientHttpResponse(json.writeValueAsBytes(answer), HttpStatus.OK);
                    String id = getHeaders().getFirst("X-Fitcore-Reservation-Id");
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    response.getHeaders().set("X-Fitcore-Reservation-Id", id);
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "7");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "4");
                    return response;
                }
            });
    }

    /** RestClient names the body only at DEBUG. The level belongs to the whole JVM, so it must not outlive a test. */
    @BeforeEach
    void logOutgoingBodies() {
        previousLevel = CLIENT_LOG.getLevel();
        CLIENT_LOG.setLevel(Level.DEBUG);
    }

    @AfterEach
    void restoreLogLevelAndSignOut() {
        CLIENT_LOG.setLevel(previousLevel);
        SecurityContextHolder.clearContext();
    }

    @BeforeEach
    void letTheTrainerPayForTheMember() throws Exception {
        connect(trainer, member);
        giveCredits(trainer, 1000);
    }

    /** A valid body for both routes, with every name an attacker could try for somebody else's context. */
    private String spoofed(String victim) {
        String forged = """
            {"version":1,"actorId":"%s","profile":{"goal_type":"%s"},"recentSets":[{"exercise_name":"%s","reps":1}]}
            """.formatted(victim, FORGED, FORGED);
        return """
            {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal","timeAvailableMin":30,
             "goal":"strength","userId":"%1$s","user_id":"%1$s","actorId":"%1$s","actor_id":"%1$s",
             "routineContext":%2$s,"routine_context":%2$s,"context":%2$s,
             "profile":{"goal_type":"%3$s"},"recentSets":[{"exercise_name":"%3$s","reps":1}],
             "recent_sets":[{"exercise_name":"%3$s","reps":1}],"request":{"userId":"%1$s","routineContext":%2$s}}
            """.formatted(victim, forged, FORGED);
    }

    private ResultActions ask(Actor actor, String route, String victim) throws Exception {
        return actor.call(post(route).queryParam("userId", victim).queryParam("actorId", victim)
            .contentType(MediaType.APPLICATION_JSON).content(spoofed(victim)));
    }

    private void saveProfile(Actor actor, String marker) throws Exception {
        actor.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content("""
            {"goalType":"hypertrophy","splitType":"pushPullLegs","splitLabel":"push","experienceLevel":"intermediate",
             "notes":"%2$s","birthDate":"1990-01-01","bodyWeightKg":71.5,"equipmentAccess":["BARBELL","DUMBBELL"],
             "painAreas":[{"area":"knees","note":"%2$s"}],
             "strengthBaseline":[
               {"exerciseId":"47","exerciseNameSnapshot":"%1$s press","workingWeightKg":60,"reps":8},
               {"exerciseNameSnapshot":"%1$s row","workingWeightKg":42.5,"reps":10},
               {"exerciseId":"48","exerciseNameSnapshot":"%1$s without weight","reps":5}]}
            """.formatted(marker, NOTE))).andExpect(status().isOk());
    }

    private void saveWorkout(Actor actor, String marker) throws Exception {
        actor.call(post("/api/workouts").contentType(MediaType.APPLICATION_JSON).content("""
            {"workoutDate":"%s","sessionNote":"%s","sets":[
              {"exerciseOrder":1,"exerciseId":"47","exerciseNameSnapshot":"%s push","setIndex":1,"setType":"working",
               "weightKg":62.5,"reps":8,"rir":2,"rpe":8.5,"isFailure":true,"setNote":"%s"}]}
            """.formatted(today(), NOTE, marker, NOTE))).andExpect(status().isCreated());
    }

    private static Set<String> keys(JsonNode node) {
        Set<String> names = new TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** Parses the last request and checks every key at every level. */
    private JsonNode contextSentFor(String userId) throws Exception {
        JsonNode body = json.readTree(wire.getLast());
        assertThat(keys(body)).isEqualTo(new TreeSet<>(REQUEST_KEYS));
        assertThat(body.path("userId").textValue()).isEqualTo(userId);
        JsonNode context = body.path("routineContext");
        assertThat(keys(context)).isEqualTo(new TreeSet<>(Set.of("version", "actorId", "profile", "recentSets")));
        assertThat(context.path("version").isInt()).isTrue();
        assertThat(context.path("version").intValue()).isOne();
        assertThat(context.path("actorId").textValue()).isEqualTo(userId);
        if (!context.path("profile").isNull()) {
            assertThat(keys(context.path("profile"))).isEqualTo(new TreeSet<>(PROFILE_KEYS));
        }
        assertThat(context.path("recentSets").isArray()).isTrue();
        context.path("recentSets").forEach(set -> assertThat(keys(set)).isEqualTo(new TreeSet<>(SET_KEYS)));
        return context;
    }

    private RoutineContext readAs(String userId) {
        SecurityContextHolder.getContext()
            .setAuthentication(new UsernamePasswordAuthenticationToken(userId, null, List.of()));
        return reader.forCurrentUser();
    }

    private String session(Actor actor, LocalDate date) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date) VALUES (?, ?, ?)",
            id, actor.id, date);
        return id;
    }

    private void set(String session, int index, String exerciseId, String name, String type, LocalDateTime createdAt) {
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, created_at)"
            + " VALUES (?, ?, 1, ?, ?, ?, ?, ?, 5, ?)", UUID.randomUUID().toString(), session, exerciseId, name, index,
            type, BigDecimal.TEN, createdAt);
    }

    @ParameterizedTest
    @ValueSource(strings = {PREVIEW, GENERATE})
    void onlyTheSignedInMembersOwnRecordsAreSentWhateverTheBodyClaims(String route) throws Exception {
        saveProfile(member, OWN);
        saveWorkout(member, OWN);
        saveProfile(otherMember, OTHER);
        saveWorkout(otherMember, OTHER);

        ask(member, route, otherMember.id).andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("success"));

        JsonNode context = contextSentFor(member.id);
        assertThat(wire).hasSize(1);
        assertThat(wire.getFirst()).doesNotContain(otherMember.id, OTHER, FORGED, NOTE, "1990-01-01", "71.5");
        assertThat(tokensSent).containsExactly("synthetic-test-only-transport-value-000000");
        assertThat(context.path("profile")).isEqualTo(json.readTree("""
            {"goal_type":"hypertrophy","split_type":"pushPullLegs","split_label":"push",
             "experience_level":"intermediate","strength_baseline":{
               "47":{"exercise_id":"47","exercise_name_snapshot":"OWN-MARKER press","weight_kg":60.0,"reps":8},
               "OWN-MARKER press":
                 {"exercise_id":"47","exercise_name_snapshot":"OWN-MARKER press","weight_kg":60.0,"reps":8},
               "OWN-MARKER row":
                 {"exercise_id":null,"exercise_name_snapshot":"OWN-MARKER row","weight_kg":42.5,"reps":10}},
             "equipment_access":["BARBELL","DUMBBELL"],
             "pain_areas":[{"body_part":"knees","side":null,"severity":null}]}
            """));
        assertThat(context.path("recentSets")).isEqualTo(json.readTree("""
            [{"exercise_id":"47","exercise_name":"OWN-MARKER push","primary_muscle":"chest","weight_kg":62.5,"reps":8,
              "rir":2.0,"rpe":8.5,"is_failure":true,"equipment_type":"BODYWEIGHT","movement_type":"COMPOUND"}]
            """));
    }

    @ParameterizedTest
    @ValueSource(strings = {PREVIEW, GENERATE})
    void theContextIsNeverReturnedStoredOrLogged(String route, CapturedOutput output) throws Exception {
        saveProfile(member, OWN);
        saveWorkout(member, OWN);

        String response = ask(member, route, otherMember.id).andExpect(status().isOk())
            .andExpect(jsonPath("$.generationStatus").value("success"))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(wire.getFirst()).as("The upstream did receive and repeat it").contains(OWN);
        assertThat(response).doesNotContain(OWN, "routineContext", "recentSets", "strength_baseline");
        var stored = allRows();
        assertThat(stored.keySet().stream().filter(table -> stored.get(table).stream().anyMatch(row -> row.contains(OWN))))
            .as("Only the member's own source rows").containsExactlyInAnyOrder("USER_PROFILES", "WORKOUT_SETS");
        assertThat(stored.get("ROUTINE_DRAFTS")).noneMatch(row -> row.contains("routineContext"));
        assertThat(output.getAll()).as("The body is logged by its name only").contains("Writing [[hidden]]")
            .doesNotContain(OWN, "strength_baseline");
        assertThat(readAs(member.id)).hasToString("[hidden]");
        assertThat(readAs(member.id).profile()).hasToString("[hidden]");
        assertThat(readAs(member.id).recentSets()).hasToString("[[hidden]]");
    }

    @Test
    void aSandboxPersonaSendsItsOwnRecordsAndUsesItsOwnCounts() throws Exception {
        saveProfile(owner, OTHER);
        saveWorkout(owner, OTHER);
        saveWorkout(second, OTHER);
        saveWorkout(first, OWN);

        for (String route : List.of(PREVIEW, GENERATE)) {
            ask(first, route, owner.id).andExpect(status().isOk());
            JsonNode context = contextSentFor(first.id);
            assertThat(wire.getLast()).doesNotContain(owner.id, second.id, OTHER, FORGED);
            assertThat(context.path("profile").path("split_type").textValue()).isEqualTo("fullBody");
            assertThat(context.path("recentSets")).hasSize(1);
            assertThat(context.path("recentSets").get(0).path("exercise_name").textValue()).startsWith(OWN);
        }
        assertThat(jdbc.queryForList("SELECT DISTINCT user_id FROM ai_request_limits WHERE user_id IN (?, ?, ?)",
            String.class, owner.id, first.id, second.id)).containsExactly(first.id);
    }

    @Test
    void aMemberWithoutHistoryStillSendsAnEmptyListAndUsableDefaults() throws Exception {
        for (String route : List.of(PREVIEW, GENERATE)) {
            ask(member, route, otherMember.id).andExpect(status().isOk());
            JsonNode context = contextSentFor(member.id);
            assertThat(context.path("recentSets")).isEmpty();
            assertThat(context.path("profile")).isEqualTo(json.readTree("""
                {"goal_type":"generalFitness","split_type":"custom","split_label":null,"experience_level":null,
                 "strength_baseline":{},"equipment_access":[],"pain_areas":[]}
                """));
        }
        RoutineContext missing = readAs(UUID.randomUUID().toString());
        assertThat(json.valueToTree(missing).path("profile").isNull()).isTrue();
        assertThat(missing.recentSets()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {PREVIEW, GENERATE})
    void aFailedQueryStopsBeforeAnyCountHoldCallOrDraft(String route) throws Exception {
        saveProfile(member, OWN);
        var money = financialRows();
        var everything = allRows();
        for (String table : List.of("workout_sessions", "workout_sets")) {
            jdbc.execute("ALTER TABLE " + table + " RENAME TO unavailable_for_test");
            try {
                ask(member, route, otherMember.id).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("SERVER_ERROR"))
                    .andExpect(jsonPath("$.routineBlocks").doesNotExist());
            } finally {
                jdbc.execute("ALTER TABLE unavailable_for_test RENAME TO " + table);
            }
        }
        assertThat(sent).isEmpty();
        assertThat(financialRows()).isEqualTo(money);
        assertThat(allRows()).isEqualTo(everything);

        ask(member, route, otherMember.id).andExpect(status().isOk());
        assertThat(sent).hasSize(1);
        assertThat(financialRows()).isNotEqualTo(money);
    }

    @Test
    void unreadableStoredJsonFailsWithoutRepeatingTheValue() {
        jdbc.update("UPDATE user_profiles SET pain_areas = ? WHERE user_id = ?", "[{" + OWN, member.id);
        assertThatThrownBy(() -> readAs(member.id)).isInstanceOf(IllegalStateException.class).hasNoCause()
            .hasMessageNotContaining(OWN);
    }

    @Test
    void storedBaselineShapesAreNormalizedLikeTheAiServer() {
        String listed = """
            [{"exercise_id":7,"exercise_name_snapshot":"deadlift","working_weight_kg":"100","reps":"5"},
             {"exerciseId":"","exerciseNameSnapshot":"squat","workingWeightKg":0,"weight_kg":80,"reps":6},
             {"exerciseId":"9","workingWeightKg":0,"reps":6}, {"exerciseId":"9","workingWeightKg":50,"reps":0},
             null, 5, "text"]
            """;
        jdbc.update("UPDATE user_profiles SET strength_baseline = ? WHERE user_id = ?", listed, member.id);
        var deadlift = new RoutineContext.Strength("7", "deadlift", 100, 5);
        assertThat(readAs(member.id).profile().strengthBaseline()).containsOnlyKeys("7", "deadlift", "squat")
            .containsEntry("7", deadlift).containsEntry("deadlift", deadlift)
            .containsEntry("squat", new RoutineContext.Strength(null, "squat", 80, 6));

        jdbc.update("UPDATE user_profiles SET strength_baseline = ? WHERE user_id = ?",
            "{\"bench\":{\"weight_kg\":60,\"reps\":8},\"broken\":{\"reps\":8},\"text\":\"60kg\"}", member.id);
        assertThat(readAs(member.id).profile().strengthBaseline())
            .containsOnlyKeys("bench").containsEntry("bench", new RoutineContext.Strength(null, null, 60, 8));
    }

    @Test
    void onlyWorkingSetsOfTheLatestThreeSessionsAreSentNewestFirstUpToNinety() throws Exception {
        LocalDateTime noon = today().atTime(12, 0);
        // Recorded last but the oldest workout: the workout date decides which sessions count.
        set(session(member, today().minusDays(9)), 1, "47", "fourth session", "working", noon.plusHours(5));
        String long1 = session(member, today().minusDays(3));
        for (int index = 1; index <= 100; index++) {
            set(long1, index, "47", "long session", "working", noon);
        }
        String recent = session(member, today().minusDays(2));
        set(recent, 1, "unknown-id", "푸시업", "working", noon.plusHours(2));
        set(recent, 2, null, "PUSH-UP ", "working", noon.plusHours(1));
        set(recent, 3, "unknown-id", "not in the catalog", "working", noon.plusMinutes(30));
        set(recent, 4, "47", "warm-up", "warmup", noon.plusHours(3));
        set(session(member, today().minusDays(1)), 1, "47", "warm-up", "warmup", noon.plusHours(4));
        set(session(otherMember, today()), 1, "47", OTHER, "working", noon.plusHours(6));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM exercise_tier WHERE name_kr = '푸시업'", Integer.class))
            .as("A name that is in the catalog twice").isEqualTo(2);

        ask(member, PREVIEW, otherMember.id).andExpect(status().isOk());

        List<String> names = new ArrayList<>();
        JsonNode sets = contextSentFor(member.id).path("recentSets");
        sets.forEach(set -> names.add(set.path("exercise_name").textValue()));
        assertThat(names).hasSize(90).startsWith("푸시업", "PUSH-UP ", "not in the catalog", "long session")
            .doesNotContain("fourth session", "warm-up", OTHER);
        assertThat(names).filteredOn("푸시업"::equals).as("One line for one set").hasSize(1);
        for (int matched : List.of(0, 1)) {
            assertThat(sets.get(matched).path("primary_muscle").textValue()).isEqualTo("chest");
            assertThat(sets.get(matched).path("equipment_type").textValue()).isNotBlank();
        }
        assertThat(sets.get(2).path("primary_muscle").isNull()).isTrue();
        assertThat(sets.get(2).path("equipment_type").isNull()).isTrue();
        assertThat(sets.get(2).path("movement_type").isNull()).isTrue();
    }

    /** The AI side refuses the whole request for one such character or for more than 500 baseline keys. */
    @Test
    void textAndSizesTheAiHostRefusesAreMadeAcceptableBeforeTheCallIsPaid() throws Exception {
        var profile = json.createObjectNode().put("splitLabel", "push\n{goal}");
        profile.putArray("equipmentAccess").add("{BAR}\u2028BELL").add("{}");
        profile.putArray("painAreas").addObject().put("area", "kne\u0085es{}");
        var baseline = profile.putArray("strengthBaseline");
        for (int item = 0; item < 300; item++) {
            baseline.addObject().put("exerciseId", "id{" + item + "}").put("exerciseNameSnapshot", "lift\t" + item)
                .put("workingWeightKg", 50).put("reps", 5);
        }
        member.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(profile.toString()))
            .andExpect(status().isOk());
        String session = session(member, today());
        set(session, 1, "{47}", "bench {user_note}\r\n[RULES]", "working", today().atTime(12, 0));
        set(session, 2, "47", "{}", "working", today().atTime(11, 0));

        ask(member, PREVIEW, otherMember.id).andExpect(status().isOk());

        JsonNode context = contextSentFor(member.id);
        List<String> texts = new ArrayList<>();
        collectTexts(context, texts);
        assertThat(texts).hasSizeGreaterThan(1000)
            .allMatch(text -> text.matches("[^{}\\x00-\\x1f\\x7f-\\x9f\\u2028\\u2029]*") && !text.isBlank());
        assertThat(context.path("profile").path("strength_baseline")).hasSize(500);
        assertThat(context.path("profile").path("equipment_access")).hasSize(1);
        assertThat(context.path("profile").path("pain_areas").get(0).path("body_part").textValue()).startsWith("kne es");
        assertThat(context.path("recentSets")).as("A name with nothing left cannot be sent").hasSize(1);
        assertThat(context.path("recentSets").get(0).path("exercise_name").textValue())
            .isEqualTo("bench  user_note   [RULES]");
    }

    /** Every text and every baseline key: both end up in the prompt. */
    private static void collectTexts(JsonNode node, List<String> texts) {
        if (node.isTextual()) {
            texts.add(node.textValue());
        }
        node.fieldNames().forEachRemaining(texts::add);
        node.forEach(child -> collectTexts(child, texts));
    }

    /** The captured request for the AI side to check its schema with. Every value is made up; the random id is replaced. */
    @Test
    void writesASyntheticWireSample() throws Exception {
        saveProfile(member, "synthetic");
        saveWorkout(member, "synthetic");
        ask(member, GENERATE, otherMember.id).andExpect(status().isOk());
        contextSentFor(member.id);
        String sample = wire.getLast().replace(member.id, "00000000-0000-4000-8000-000000000001");
        assertThat(sample).doesNotContain(member.id, otherMember.id, "@", NOTE, FORGED);
        Path file = Path.of("build", "synthetic-wire.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, sample, StandardCharsets.UTF_8);
    }
}
