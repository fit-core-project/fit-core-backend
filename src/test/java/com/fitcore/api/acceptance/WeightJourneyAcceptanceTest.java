package com.fitcore.api.acceptance;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.weight.feedback.WeightAnalyticsService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Generate, save, reload, play, judge and analyse, through real logins, filters, gates, ledgers, Flyway and H2. Only the
 * last HTTP transport to the AI host is replaced, so no request leaves this machine. Every account and value is made up.
 */
@TestPropertySource(properties = {"app.auth.demo-token-enabled=true", "ai.server.url=http://offline.invalid",
    "ai.limits.user-per-minute=1000", "ai.limits.global-per-minute=1000",
    "fit.trainer.cost.enabled=true", "fit.trainer.cost.evidence.cycle=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.evidence.paid-disabled=true", "fit.trainer.cost.cycle.id=weight-journey",
    "fit.trainer.cost.cycle.grant-usd=53", "fit.trainer.cost.cycle.external-usd=0",
    "fit.trainer.cost.cycle.qa-held-usd=15", "fit.trainer.cost.cycle.reserve-usd=5.30",
    "fit.trainer.cost.cycle.member-limit-usd=28.02", "fit.trainer.cost.cycle.trainer-limit-usd=4.67",
    "fit.trainer.cost.features.routine.model=synthetic", "fit.trainer.cost.features.routine.max-input=500",
    "fit.trainer.cost.features.routine.max-output=500", "fit.trainer.cost.features.routine.input-usd-per-million=10",
    "fit.trainer.cost.features.routine.output-usd-per-million=10",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=10000",
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-test-only-transport-value-000000"})
class WeightJourneyAcceptanceTest extends TrainerApprovalSupport {
    private static final String WEIGHT = "/api/weight";
    private static final String GENERATE = "/api/routines/generate";
    private static final String GENERATE_ROUTINE = "/api/ai/generate-routine";
    private static final String FINALIZE = "/api/routines/drafts/{id}/finalize";
    private static final String SHARES = "/api/trainer/shares";
    /** Both are in the catalog. The member has only ever done the first one. */
    private static final String BENCH = "30";
    private static final String OVERHEAD_PRESS = "75";
    /** Inside the 0 to 500 kg the response check accepts, so only the final override can remove it. */
    private static final String UNSAFE = "487.5";
    private static final String FORGED = "forged-by-ai";
    /** The next real step after 60 kg was done for every target rep in two sessions in a row. */
    private static final String EARNED = "62.5";
    private static final String NO_RESULTS = """
        {"count":0,"adopted":0,"modified":0,"rejected":0,"targetMet":0,"tooLight":0,"tooHeavy":0,"failures":0,
         "meanAbsoluteErrorKg":null,"byEquipment":[]}
        """;

    private enum Outage { NONE, REFUSED, TIMEOUT, UNAVAILABLE }

    @Autowired JdbcTemplate jdbc;
    @Autowired WeightAnalyticsService analytics;
    @MockitoBean HttpComponentsClientHttpRequestFactory aiRequestFactory;

    private final List<String> sent = new CopyOnWriteArrayList<>();
    private volatile Outage outage = Outage.NONE;

    @DynamicPropertySource
    static void currentCycle(DynamicPropertyRegistry properties) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        properties.add("fit.trainer.cost.cycle.starts-at", () -> now.minusSeconds(3600).toString());
        properties.add("fit.trainer.cost.cycle.expires-at", () -> now.plusSeconds(3600).toString());
    }

    /** A valid routine with weights nobody should lift, plus a recommendation the AI has no right to make. */
    @BeforeEach
    void unsafeAi() throws Exception {
        String set = """
            {"setIndex":%d,"setType":"%s","targetReps":10,"targetWeightKg":487.5,"targetRir":2,"targetRestSec":120,
             "weightRecommendation":{"recommendationId":"forged-by-ai","exerciseId":"30","weightKg":487.5,
               "confidence":"HIGH","reasons":["forged-by-ai"],"exploration":false,"recent":[],"version":"forged-by-ai",
               "blocked":false}}
            """;
        String block = """
            {"order":%d,"exerciseId":"%s","exerciseName":"%s","primaryMuscles":["%s"],"equipmentType":"BARBELL",
             "defaultRestSec":120,"exerciseRationale":"운동","substitutionCandidates":[],"prescription":[%s]}
            """;
        String answer = """
            {"routineDraftId":"synthetic","generationStatus":"success","statusReasonCode":"none","isFallback":false,
             "summaryTitle":"루틴","rationaleSummary":["운동"],"totalEstimatedTime":40,"warnings":[],
             "routineBlocks":[%s,%s]}
            """.formatted(
            block.formatted(1, BENCH, "바벨 벤치프레스", "chest", String.join(",", set.formatted(1, "warmup"),
                set.formatted(2, "working"), set.formatted(3, "working"), set.formatted(4, "working"))),
            block.formatted(2, OVERHEAD_PRESS, "바벨 오버헤드 프레스", "front-deltoids", set.formatted(1, "working")));
        assertThat(answer).contains(UNSAFE, FORGED);

        when(aiRequestFactory.createRequest(any(URI.class), any(HttpMethod.class))).thenAnswer(invocation ->
            new MockClientHttpRequest(invocation.getArgument(1, HttpMethod.class), invocation.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    sent.add(getURI().getPath());
                    switch (outage) {
                        case REFUSED -> throw new ConnectException("Connection refused");
                        case TIMEOUT -> throw new SocketTimeoutException("Read timed out");
                        case UNAVAILABLE -> {
                            return new MockClientHttpResponse(new byte[0], HttpStatus.SERVICE_UNAVAILABLE);
                        }
                        case NONE -> { }
                    }
                    var response = new MockClientHttpResponse(answer.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    response.getHeaders().set("X-Fitcore-Reservation-Id",
                        getHeaders().getFirst("X-Fitcore-Reservation-Id"));
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "7");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "4");
                    return response;
                }
            });
    }

    // ---------------------------------------------------------------- journeys

    @Test
    void aGeneratedRoutineIsSavedPlayedJudgedAndAnalysedOnlyWithConsent() throws Exception {
        trainedTwice(member);
        String machine = registerBarbell(member);

        JsonNode draft = generate(member);
        assertThat(draft.required("generationStatus").asText()).isEqualTo("success");
        assertThat(draft.toString()).as("Nothing the AI said about weight is left").doesNotContain(UNSAFE, FORGED);
        List<JsonNode> generated = sets(draft, BENCH);
        assertThat(generated).hasSize(4);
        assertThat(generated.getFirst().required("targetWeightKg").isNull()).as("A warm-up is not guessed").isTrue();
        assertThat(generated.getFirst().has("weightRecommendation")).isFalse();
        for (JsonNode set : generated.subList(1, 4)) {
            assertKg(set.required("targetWeightKg"), EARNED);
            JsonNode recommendation = set.required("weightRecommendation");
            assertEarned(recommendation);
            assertThat(owners(recommendation)).as("A stored recommendation of this member").containsExactly(member.id);
        }
        JsonNode unknown = sets(draft, OVERHEAD_PRESS).getFirst();
        assertThat(unknown.required("targetWeightKg").isNull()).as("No history, so no number").isTrue();
        assertNoHistory(unknown.required("weightRecommendation"));

        String draftId = draft.required("routineDraftId").asText();
        assertThat(jdbc.queryForObject("SELECT response_payload_snapshot FROM routine_drafts WHERE routine_draft_id = ?",
            String.class, draftId)).contains(EARNED).doesNotContain(UNSAFE, FORGED, "weightRecommendation");
        String finalId = save(member, draftId, draft);
        JsonNode reloaded = body(member.call(get(FINAL, finalId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.userId").value(member.id))).required("finalRoutinePayload");
        assertThat(reloaded.required("routineBlocks")).as("Saved as decided, without the private recent sets")
            .isEqualTo(withoutRecommendations(draft));

        // The player starts from the saved routine and judges every set it does.
        JsonNode planned = sets(reloaded, BENCH).get(1);
        String firstId = generated.get(1).required("weightRecommendation").required("recommendationId").asText();
        judge(member, firstId, "ACCEPTED", "");
        judge(member, firstId, "ACCEPTED",
            ",\"actualWeightKg\":62.5,\"actualReps\":11,\"actualRir\":1,\"failed\":false,\"setType\":\"WORKING\"");

        String done = "{\"weightKg\":62.5,\"reps\":11,\"rir\":1}";
        JsonNode second = recommend(member, planned, done);
        assertKg(second.required("weightKg"), EARNED);
        judge(member, second.required("recommendationId").asText(), "MODIFIED",
            ",\"actualWeightKg\":60,\"actualReps\":4,\"failed\":true,\"reason\":\"" + PRIVATE_NOTE + "\"");

        JsonNode third = recommend(member, planned, done + ",{\"weightKg\":60,\"reps\":4,\"failed\":true}");
        assertKg(third.required("weightKg"), "55");
        assertThat(texts(third.required("reasons"))).contains("TODAY_TOO_HARD");
        judge(member, third.required("recommendationId").asText(), "REJECTED", ",\"stopReason\":\"" + PRIVATE_NOTE + "\"");

        String workoutId = playTwoSets(member, finalId);
        JsonNode workout = body(member.call(get(WORKOUT, workoutId)).andExpect(status().isOk()));
        assertThat(workout.required("sourceRoutineFinalId").asText()).isEqualTo(finalId);
        assertKg(workout.required("sets").get(0).required("weightKg"), EARNED);
        assertKg(workout.required("sets").get(1).required("weightKg"), "60");
        JsonNode next = recommend(member, planned, "");
        assertThat(next.required("weightKg").decimalValue()).as("A failed set is never followed by an increase")
            .isPositive().isLessThanOrEqualTo(new BigDecimal("60"));
        assertThat(next.required("recent")).hasSize(3);
        assertThat(next.required("recent").get(0).required("date").asText()).isEqualTo(today().toString());
        assertKg(next.required("recent").get(0).required("weightKg"), EARNED);

        // Results are the member's own from the start. Analysing them needs a separate yes, and ends with a no.
        JsonNode results = read(member, "/feedback");
        assertThat(results).hasSize(3);
        assertThat(read(member, "/analytics-consent").required("enabled").asBoolean()).isFalse();
        assertThat(read(member, "/analytics")).isEqualTo(json.readTree(NO_RESULTS));
        consent(member, true);
        assertThat(read(member, "/analytics")).isEqualTo(json.readTree("""
            {"count":3,"adopted":1,"modified":1,"rejected":1,"targetMet":1,"tooLight":0,"tooHeavy":0,"failures":1,
             "meanAbsoluteErrorKg":1.25,"byEquipment":[{"equipmentId":"%s","count":3,"meanAbsoluteErrorKg":1.25}]}
            """.formatted(machine)));
        analytics.aggregateWeeks(today().plusWeeks(1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM weight_feedback_weekly", Integer.class))
            .as("One consenting person is never published as a group").isZero();
        consent(member, false);
        assertThat(read(member, "/analytics")).isEqualTo(json.readTree(NO_RESULTS));
        assertThat(read(member, "/feedback")).as("Withdrawing keeps the member's own results").isEqualTo(results);

        assertThat(sent).as("One AI call for the whole journey").containsExactly(GENERATE_ROUTINE);
    }

    /** Python is down in three different ways. Saved routines, recommendations, results and analytics must not notice. */
    @ParameterizedTest
    @CsvSource({"REFUSED,ai_connection_refused", "TIMEOUT,ai_timeout", "UNAVAILABLE,ai_remote_error"})
    void weightsAreStillRecommendedWhenPythonIsUnavailable(Outage kind, String reason) throws Exception {
        trainedTwice(member);
        String machine = registerBarbell(member);
        outage = kind;

        JsonNode draft = generate(member);
        assertThat(draft.required("generationStatus").asText()).isEqualTo("fallback");
        assertThat(draft.required("isFallback").asBoolean()).isTrue();
        assertThat(draft.required("statusReasonCode").asText()).isEqualTo(reason);
        assertThat(draft.required("routineBlocks")).isNotEmpty();
        for (JsonNode block : draft.required("routineBlocks")) {
            for (JsonNode set : block.required("prescription")) {
                assertThat(set.required("targetWeightKg").isNull()).isTrue();
                assertNoHistory(set.required("weightRecommendation"));
            }
        }
        String fallbackId = save(member, draft.required("routineDraftId").asText(), draft);
        member.call(get(FINAL, fallbackId)).andExpect(status().isOk());
        assertThat(sent).as("The failed call is not repeated").containsExactly(GENERATE_ROUTINE);

        var charges = aiCharges();
        String manualId = saveManualBench(member);
        JsonNode planned = sets(body(member.call(get(FINAL, manualId)).andExpect(status().isOk()))
            .required("finalRoutinePayload"), BENCH).getFirst();
        JsonNode offline = recommend(member, planned, "");
        assertEarned(offline);
        judge(member, offline.required("recommendationId").asText(), "ACCEPTED",
            ",\"actualWeightKg\":62.5,\"actualReps\":10,\"actualRir\":2");
        playTwoSets(member, manualId);
        consent(member, true);
        JsonNode summary = read(member, "/analytics");
        assertThat(summary.required("count").asInt()).isOne();
        assertThat(summary.required("targetMet").asInt()).isOne();
        assertThat(summary.required("byEquipment").get(0).required("equipmentId").asText()).isEqualTo(machine);

        assertThat(sent).as("Nothing after the generation asked the AI host").hasSize(1);
        assertThat(aiCharges()).as("and nothing was charged for it").isEqualTo(charges);
    }

    // ---------------------------------------------------------------- isolation

    /** The operator and both trainers are strangers too: neither a role, nor a link, nor paying for the routine opens it. */
    @Test
    void nobodyElseCanReadUseOrChangeTheMembersJourney() throws Exception {
        trainedTwice(member);
        String machine = registerBarbell(member);
        JsonNode draft = generate(member);
        String draftId = draft.required("routineDraftId").asText();
        String finalId = save(member, draftId, draft);
        String workoutId = playTwoSets(member, finalId);
        String recommendationId = sets(draft, BENCH).get(1).required("weightRecommendation")
            .required("recommendationId").asText();
        judge(member, recommendationId, "ACCEPTED", ",\"actualWeightKg\":62.5,\"actualReps\":11");
        consent(member, true);
        var before = privateView(member);

        for (Actor outsider : List.of(otherMember, trainer, otherTrainer, owner)) {
            outsider.call(get(FINAL, finalId)).andExpect(status().isForbidden());
            outsider.call(jsonBody(post(FINALIZE, draftId), finalRequest(draft))).andExpect(status().isForbidden());
            outsider.call(jsonBody(post("/api/workouts"), twoSets(finalId))).andExpect(status().isForbidden());
            outsider.call(get(WORKOUT, workoutId)).andExpect(status().isNotFound());

            String judgement = "{\"recommendationId\":\"" + recommendationId + "\",\"decision\":\"REJECTED\",\"userId\":\""
                + member.id + "\"}";
            outsider.call(jsonBody(post(WEIGHT + "/feedback").queryParam("userId", member.id), judgement))
                .andExpect(status().isNotFound());
            outsider.call(jsonBody(put(WEIGHT + "/equipment/{id}", machine), barbell())).andExpect(status().isNotFound());
            outsider.call(post(WEIGHT + "/equipment/{id}/select", machine)).andExpect(status().isNotFound());
            outsider.call(delete(WEIGHT + "/equipment/{id}", machine)).andExpect(status().isNotFound());
            outsider.call(jsonBody(post(WEIGHT + "/recommend"),
                "{\"exerciseId\":\"30\",\"equipmentId\":\"" + machine + "\"}")).andExpect(status().isNotFound());
            for (String records : List.of("feedback", "prescriptions", "equipment")) {
                assertThat(outsider.call(get(WEIGHT + "/members/{id}/" + records, member.id)).andReturn().getResponse()
                    .getStatus()).as(records).isIn(403, 404);
            }

            // The same questions about themselves are answered from their own, empty records.
            assertNoHistory(body(outsider.call(jsonBody(post(WEIGHT + "/recommend").queryParam("userId", member.id),
                "{\"exerciseId\":\"30\",\"userId\":\"" + member.id + "\"}")).andExpect(status().isOk())));
            consent(outsider, true);
            assertThat(read(outsider, "/analytics")).isEqualTo(json.readTree(NO_RESULTS));
            assertThat(read(outsider, "/feedback")).isEmpty();
            assertThat(read(outsider, "/equipment")).isEmpty();
            assertThat(read(outsider, "/prescriptions")).isEmpty();
        }

        JsonNode foreign = generate(otherMember);
        for (JsonNode block : foreign.required("routineBlocks")) {
            for (JsonNode set : block.required("prescription")) {
                assertThat(set.required("targetWeightKg").isNull()).isTrue();
                if (set.has("weightRecommendation")) assertNoHistory(set.required("weightRecommendation"));
            }
        }
        assertThat(privateView(member)).as("The rightful owner still has everything, unchanged").isEqualTo(before);
    }

    @Test
    void theTrainersLimitAlsoBeatsTheAiAndEndsWithTheMembersPermission() throws Exception {
        String workoutId = trainedTwice(member);
        registerBarbell(member);
        String memberPath = WEIGHT + "/members/" + member.id;
        String cap = "{\"maxWeightKg\":50}";
        shareWorkout(connect(trainer, member), workoutId);
        for (String records : List.of("/feedback", "/prescriptions")) {
            trainer.call(get(memberPath + records)).andExpect(status().isNotFound());
        }
        trainer.call(jsonBody(put(memberPath + "/prescriptions/" + BENCH), cap)).andExpect(status().isNotFound());

        member.call(jsonBody(put(WEIGHT + "/sharing"), "{\"enabled\":true}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.trainerId").value(trainer.id));
        trainer.call(jsonBody(put(memberPath + "/prescriptions/" + BENCH), cap)).andExpect(status().isOk());
        otherTrainer.call(jsonBody(put(memberPath + "/prescriptions/" + BENCH), "{\"maxWeightKg\":400}"))
            .andExpect(status().isNotFound());

        member.call(jsonBody(put(WEIGHT + "/sharing"), "{\"enabled\":false}")).andExpect(status().isOk());
        assertKg(sets(generate(member), BENCH).get(1).required("targetWeightKg"), EARNED);
        member.call(jsonBody(put(WEIGHT + "/sharing"), "{\"enabled\":true}")).andExpect(status().isOk());
        trainer.call(jsonBody(put(memberPath + "/prescriptions/" + BENCH), cap)).andExpect(status().isOk());
        JsonNode limited = generate(member);
        assertThat(limited.toString()).doesNotContain(UNSAFE, FORGED);
        for (JsonNode set : sets(limited, BENCH).subList(1, 4)) {
            assertKg(set.required("targetWeightKg"), "50");
            assertThat(texts(set.required("weightRecommendation").required("reasons"))).contains("TRAINER_LIMIT");
        }
        judge(member, sets(limited, BENCH).get(1).required("weightRecommendation").required("recommendationId").asText(),
            "ACCEPTED", ",\"actualWeightKg\":50,\"actualReps\":12,\"pain\":true,\"formIssue\":true,"
                + "\"reason\":\"" + PRIVATE_NOTE + "\",\"stopReason\":\"" + PRIVATE_NOTE + "\"");
        JsonNode mine = read(member, "/feedback");
        assertThat(mine.required(0).required("reason").asText()).isEqualTo(PRIVATE_NOTE);
        JsonNode visible = body(trainer.call(get(memberPath + "/feedback")).andExpect(status().isOk()));
        assertThat(visible).hasSize(1);
        assertThat(visible.toString()).doesNotContain(PRIVATE_NOTE);
        for (String field : List.of("pain", "formIssue", "reason", "stopReason")) {
            assertThat(visible.required(0).has(field)).isFalse();
        }
        for (String field : List.of("recommendationId", "decision", "actualWeightKg", "actualReps")) {
            assertThat(visible.required(0).required(field)).isEqualTo(mine.required(0).required(field));
        }
        for (Actor outsider : List.of(otherTrainer, otherMember, owner)) {
            outsider.call(get(memberPath + "/feedback")).andExpect(status().isNotFound());
        }

        member.call(jsonBody(put(WEIGHT + "/sharing"), "{\"enabled\":false}")).andExpect(status().isOk());
        for (String records : List.of("/feedback", "/prescriptions")) {
            trainer.call(get(memberPath + records)).andExpect(status().isNotFound());
        }
        // Removing the coach does not remove the member's pain report.
        JsonNode stopped = sets(generate(member), BENCH).get(1);
        assertThat(stopped.required("targetWeightKg").isNull()).isTrue();
        assertThat(stopped.required("weightRecommendation").required("blocked").asBoolean()).isTrue();
    }

    // ---------------------------------------------------------------- pain and demo

    @Test
    void painStopsTheRecommendationInsteadOfLoweringIt() throws Exception {
        trainedTwice(member);
        registerBarbell(member);
        String hurtToday = "{\"exerciseId\":\"30\",\"pain\":true}";
        String hurtInASet = "{\"exerciseId\":\"30\",\"previousSets\":[{\"weightKg\":60,\"reps\":5,\"pain\":true}]}";
        for (String request : List.of(hurtToday, hurtInASet)) {
            JsonNode stopped = body(member.call(jsonBody(post(WEIGHT + "/recommend"), request)).andExpect(status().isOk()));
            assertThat(stopped.required("weightKg").isNull()).isTrue();
            assertThat(stopped.required("blocked").asBoolean()).isTrue();
            assertThat(stopped.required("exploration").asBoolean()).isFalse();
            assertThat(texts(stopped.required("reasons"))).contains("PAIN");
        }
        assertThat(sent).isEmpty();
    }

    /** The unsigned demo login is gone. The old flag above and the old account id must not open any step. */
    @Test
    void neitherTheOldDemoLoginNorAnAnonymousCallReachesAnyStep() throws Exception {
        trainedTwice(member);
        JsonNode draft = generate(member);
        sent.clear();
        var rows = weightRows();
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            "{\"demo\":true,\"sub\":\"interviewer.demo@fit-core.local\",\"userId\":\"demo-user-001\"}"
                .getBytes(StandardCharsets.UTF_8));

        for (String authorization : new String[] {null, "Bearer e30." + payload + ".demo"}) {
            for (MockHttpServletRequestBuilder request : List.of(
                jsonBody(post(GENERATE), generateRequest()),
                jsonBody(post(FINALIZE, draft.required("routineDraftId").asText()), finalRequest(draft)),
                jsonBody(post("/api/workouts"), twoSets(null)),
                jsonBody(post(WEIGHT + "/recommend"), "{\"exerciseId\":\"30\",\"userId\":\"demo-user-001\"}"),
                jsonBody(post(WEIGHT + "/feedback"), "{\"recommendationId\":\"x\",\"decision\":\"ACCEPTED\"}"),
                jsonBody(post(WEIGHT + "/equipment"), barbell()),
                jsonBody(put(WEIGHT + "/analytics-consent"), "{\"enabled\":true}"),
                jsonBody(put(WEIGHT + "/sharing"), "{\"enabled\":true}"),
                get(WEIGHT + "/feedback"), get(WEIGHT + "/analytics"), get(WEIGHT + "/analytics-consent"),
                get(WEIGHT + "/equipment"), get(WEIGHT + "/prescriptions"), get(WEIGHT + "/sharing"),
                get(WEIGHT + "/members/{id}/feedback", member.id))) {
                if (authorization != null) request.header(HttpHeaders.AUTHORIZATION, authorization);
                mvc.perform(request.accept(MediaType.APPLICATION_JSON)).andExpect(status().isUnauthorized());
            }
        }
        assertThat(sent).isEmpty();
        assertThat(weightRows()).isEqualTo(rows);
    }

    // ---------------------------------------------------------------- steps

    /** 60 kg for the top of the rep range with reps to spare, four and two days ago. Returns the later workout. */
    private String trainedTwice(Actor actor) throws Exception {
        String id = null;
        for (int daysAgo : List.of(4, 2)) {
            ObjectNode workout = json.createObjectNode().put("workoutDate", today().minusDays(daysAgo).toString());
            for (int index = 1; index <= 3; index++) {
                benchSet(workout, index, "60", 12, 2, false);
            }
            id = body(actor.call(jsonBody(post("/api/workouts"), workout.toString())).andExpect(status().isCreated()))
                .required("id").asText();
        }
        return id;
    }

    private String playTwoSets(Actor actor, String finalId) throws Exception {
        return body(actor.call(jsonBody(post("/api/workouts"), twoSets(finalId))).andExpect(status().isCreated())
            .andExpect(jsonPath("$.userId").value(actor.id))).required("id").asText();
    }

    private String twoSets(String finalId) {
        ObjectNode workout = json.createObjectNode().put("workoutDate", today().toString());
        if (finalId != null) workout.put("sourceRoutineFinalId", finalId);
        benchSet(workout, 1, EARNED, 11, 1, false);
        benchSet(workout, 2, "60", 4, 0, true);
        return workout.toString();
    }

    private static void benchSet(ObjectNode workout, int index, String kg, int reps, int rir, boolean failure) {
        workout.withArray("sets").addObject().put("exerciseOrder", 1).put("exerciseId", BENCH)
            .put("exerciseNameSnapshot", "바벨 벤치프레스").put("setIndex", index).put("setType", "working")
            .put("weightKg", new BigDecimal(kg)).put("reps", reps).put("rir", rir).put("isFailure", failure);
    }

    private String registerBarbell(Actor actor) throws Exception {
        return body(actor.call(jsonBody(post(WEIGHT + "/equipment"), barbell())).andExpect(status().isOk())
            .andExpect(jsonPath("$.selected").value(true))).required("id").asText();
    }

    private static String barbell() {
        return """
            {"gymName":"synthetic gym","alias":"bench 1","exerciseId":"30","unitKg":2.5,"weightsKg":[],"selected":true,
             "sharedWithTrainer":false}
            """;
    }

    private static String generateRequest() {
        return """
            {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal","timeAvailableMin":40,
             "goal":"hypertrophy"}
            """;
    }

    /** A member needs a trainer who pays for the routine: 30 credits, exactly what one costs. */
    private JsonNode generate(Actor actor) throws Exception {
        Actor payer = actor == otherMember ? otherTrainer : trainer;
        if (jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE member_id = ? AND active_marker = 1",
            Integer.class, actor.id) == 0) {
            connect(payer, actor);
        }
        giveCredits(payer, 30);
        return body(actor.call(jsonBody(post(GENERATE), generateRequest())).andExpect(status().isOk()));
    }

    /** What the app sends back: the blocks exactly as they were received, recommendations included. */
    private String finalRequest(JsonNode draft) {
        ObjectNode payload = json.createObjectNode().put("fallback", draft.required("isFallback").asBoolean());
        for (String name : List.of("generationStatus", "statusReasonCode", "summaryTitle", "totalEstimatedTime",
            "rationaleSummary", "warnings", "routineBlocks")) {
            payload.set(name, draft.required(name));
        }
        ObjectNode request = json.createObjectNode().put("targetWorkoutDate", today().toString())
            .put("acceptedWithoutEdits", true);
        request.putArray("userEditSummary");
        return request.set("finalRoutinePayload", payload).toString();
    }

    private String save(Actor actor, String draftId, JsonNode draft) throws Exception {
        return body(actor.call(jsonBody(post(FINALIZE, draftId), finalRequest(draft))).andExpect(status().isOk()))
            .required("routineFinalId").asText();
    }

    private String saveManualBench(Actor actor) throws Exception {
        String draftId = body(actor.call(post("/api/routines/drafts/manual")).andExpect(status().isOk()))
            .required("routineDraftId").asText();
        return body(actor.call(jsonBody(post(FINALIZE, draftId), """
            {"targetWorkoutDate":"%s","acceptedWithoutEdits":false,"userEditSummary":[],"finalRoutinePayload":{
             "routineBlocks":[{"order":1,"exerciseId":"30","exerciseName":"바벨 벤치프레스","prescription":[
              {"setIndex":1,"setType":"working","targetReps":10,"targetWeightKg":60,"targetRir":2,"targetRestSec":120}]}]}}
            """.formatted(today()))).andExpect(status().isOk())).required("routineFinalId").asText();
    }

    /** Asks for the next set the way the player does: the saved target plus what was already done today. */
    private JsonNode recommend(Actor actor, JsonNode planned, String previousSets) throws Exception {
        return body(actor.call(jsonBody(post(WEIGHT + "/recommend"), """
            {"exerciseId":"30","exerciseName":"바벨 벤치프레스","setIndex":%d,"targetReps":%d,"targetRir":%d,
             "readiness":"NORMAL","previousSets":[%s]}
            """.formatted(planned.required("setIndex").asInt(), planned.required("targetReps").asInt(),
            planned.required("targetRir").asInt(), previousSets))).andExpect(status().isOk()));
    }

    private void judge(Actor actor, String recommendationId, String decision, String fields) throws Exception {
        actor.call(jsonBody(post(WEIGHT + "/feedback"), "{\"recommendationId\":\"" + recommendationId
            + "\",\"decision\":\"" + decision + "\"" + fields + "}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.recommendationId").value(recommendationId))
            .andExpect(jsonPath("$.decision").value(decision));
    }

    private void consent(Actor actor, boolean enabled) throws Exception {
        actor.call(jsonBody(put(WEIGHT + "/analytics-consent"), "{\"enabled\":" + enabled + "}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(enabled));
    }

    private JsonNode read(Actor actor, String path) throws Exception {
        return body(actor.call(get(WEIGHT + path)).andExpect(status().isOk()));
    }

    /** The existing sharing steps: sensitive consent, sharing consent for this link, preview, then the workout itself. */
    private void shareWorkout(String linkId, String workoutId) throws Exception {
        member.call(jsonBody(put("/api/trainer/privacy/consents/SENSITIVE"), json.createObjectNode()
            .put("version", ConsentPurpose.SENSITIVE.version()).put("confirmed", true).toString()))
            .andExpect(status().isOk());
        String consentPath = SHARES + "/links/" + linkId + "/consent";
        JsonNode notice = body(member.call(get(consentPath)).andExpect(status().isOk()));
        member.call(jsonBody(put(consentPath), json.createObjectNode().put("confirmed", true)
            .set("noticeVersion", notice.required("noticeVersion")).toString())).andExpect(status().isOk());
        ObjectNode item = json.createObjectNode().put("linkId", linkId).put("itemType", "WORKOUT").put("itemId", workoutId);
        JsonNode preview = body(member.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        item.put("confirmed", true);
        item.set("noticeVersion", preview.required("noticeVersion"));
        item.set("previewHash", preview.required("previewHash"));
        member.call(submit(SHARES, item)).andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder jsonBody(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    // ---------------------------------------------------------------- checks

    private static void assertKg(JsonNode actual, String expected) {
        assertThat(actual.isNumber()).as("a number, not %s", actual).isTrue();
        assertThat(actual.decimalValue()).isEqualByComparingTo(expected);
    }

    private static void assertEarned(JsonNode recommendation) {
        assertKg(recommendation.required("weightKg"), EARNED);
        assertThat(recommendation.required("recommendationId").asText()).hasSize(36);
        assertThat(recommendation.required("exerciseId").asText()).isEqualTo(BENCH);
        assertThat(recommendation.required("confidence").asText()).isEqualTo("HIGH");
        assertThat(recommendation.required("blocked").asBoolean()).isFalse();
        assertThat(recommendation.required("exploration").asBoolean()).isFalse();
        assertThat(texts(recommendation.required("reasons"))).contains("TWO_SESSIONS_AT_CEILING");
        assertThat(recommendation.required("recent")).hasSize(2);
        assertThat(recommendation.required("recent").get(0).required("date").asText())
            .isEqualTo(today().minusDays(2).toString());
        assertKg(recommendation.required("recent").get(0).required("weightKg"), "60");
    }

    private static void assertNoHistory(JsonNode recommendation) {
        assertThat(recommendation.required("weightKg").isNull()).isTrue();
        assertThat(recommendation.required("confidence").asText()).isEqualTo("LOW");
        assertThat(recommendation.required("recent")).isEmpty();
        assertThat(recommendation.required("exploration").asBoolean()).isTrue();
        assertThat(texts(recommendation.required("reasons"))).contains("NO_HISTORY");
        assertThat(recommendation.required("recommendationId").asText()).hasSize(36);
    }

    private static List<JsonNode> sets(JsonNode routine, String exerciseId) {
        List<JsonNode> sets = new ArrayList<>();
        for (JsonNode block : routine.required("routineBlocks")) {
            if (block.required("exerciseId").asText().equals(exerciseId)) block.required("prescription").forEach(sets::add);
        }
        assertThat(sets).as("sets of exercise %s", exerciseId).isNotEmpty();
        return sets;
    }

    private static JsonNode withoutRecommendations(JsonNode routine) {
        JsonNode blocks = routine.required("routineBlocks").deepCopy();
        blocks.forEach(block -> block.required("prescription")
            .forEach(set -> ((ObjectNode) set).remove("weightRecommendation")));
        return blocks;
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNode::asText).toList();
    }

    private List<String> owners(JsonNode recommendation) {
        return jdbc.queryForList("SELECT user_id FROM weight_recommendations WHERE recommendation_id = ?", String.class,
            recommendation.required("recommendationId").asText());
    }

    private Map<String, JsonNode> privateView(Actor actor) throws Exception {
        Map<String, JsonNode> view = new TreeMap<>();
        for (String path : List.of("/feedback", "/analytics", "/analytics-consent", "/equipment")) {
            view.put(path, read(actor, path));
        }
        for (String path : List.of("/api/routines/finals", "/api/workouts/recent")) {
            view.put(path, body(actor.call(get(path)).andExpect(status().isOk())).required("content"));
        }
        assertThat(view.values()).as("The snapshot must see data").noneMatch(part -> part.isEmpty());
        return view;
    }

    private Map<String, List<String>> aiCharges() {
        return snapshot(List.of("ai_request_limits", "ai_budget_cycles", "ai_budget_reservations", "ai_dispatch_claims",
            "trainer_credit_accounts", "trainer_credit_charges"));
    }

    private Map<String, List<String>> weightRows() {
        return snapshot(List.of("weight_recommendations", "weight_feedback", "weight_analytics_consents",
            "weight_equipment", "weight_trainer_permissions", "routine_drafts", "routine_finals", "workout_sessions"));
    }

    private Map<String, List<String>> snapshot(List<String> tables) {
        Map<String, List<String>> rows = new TreeMap<>();
        for (String table : tables) {
            rows.put(table, jdbc.queryForList("SELECT * FROM " + table).stream().map(Object::toString).sorted().toList());
        }
        return rows;
    }
}
