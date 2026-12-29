package com.fitcore.api.acceptance;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.global.auth.SandboxFilter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The weight API contract through the real filter chain and committed H2 rows, as one sandbox trainer and two sandbox
 * members. It needs every weight module (V30-V32, engine, history, recommendation) in the same build.
 *
 * <p>After every test: nothing was sent to the AI host, no usage or money changed, and no real account gained a row.
 */
class SandboxWeightAcceptanceTest extends SandboxPaidSupport {
    private static final String WEIGHT = "/api/weight";
    private static final String EQUIPMENT = WEIGHT + "/equipment";
    private static final String SHARING = WEIGHT + "/sharing";
    private static final String PRESCRIPTIONS = WEIGHT + "/prescriptions";
    private static final String FEEDBACK = WEIGHT + "/feedback";
    private static final String CONSENT = WEIGHT + "/analytics-consent";
    private static final String ANALYTICS = WEIGHT + "/analytics";
    private static final String OF_MEMBER = WEIGHT + "/members/{memberId}";
    private static final String PRESCRIPTION = OF_MEMBER + "/prescriptions/{exerciseId}";
    private static final String SHARES = "/api/trainer/shares";
    private static final String PRIVACY = "/api/trainer/privacy/consents/";

    private static final String EXERCISE = "랫풀다운";
    private static final String GYM = "비공개 헬스장";

    /** The two machines share no weight, so an answer always shows which machine it was made for. */
    private static final List<Double> TENS = List.of(30.0, 40.0, 50.0, 60.0, 70.0);
    private static final List<Double> FIVES = List.of(35.0, 45.0, 55.0, 65.0, 75.0);

    /** Far below what both members lift, so only a trainer's limit explains an answer at or under it. */
    private static final int LIMIT = 40;

    private String exerciseId;
    private Map<String, List<String>> money;
    private Map<String, List<String>> outsiders;

    @BeforeEach
    void chooseTheExerciseAndRememberEveryoneElse() throws Exception {
        for (JsonNode exercise : body(first.call(get("/api/exercises/catalog")).andExpect(status().isOk()))) {
            if (EXERCISE.equals(exercise.required("nameKr").asText())) {
                exerciseId = exercise.required("id").asText();
            }
        }
        assertThat(exerciseId).as(EXERCISE + " in the catalog").isNotNull();
        money = financialRows();
        outsiders = outsiderRows();
    }

    @AfterEach
    void nothingWasPaidAndNoRealAccountChanged() {
        assertThat(sent).as("Requests to the AI host").isEmpty();
        assertThat(financialRows()).as("AI usage and money").isEqualTo(money);
        assertThat(outsiderRows()).as("Rows of the owner and of real accounts").isEqualTo(outsiders);
    }

    // ---------------------------------------------------------------- who may enter

    @Test
    void onlyTheOwnerEntersAndNoRefusedRequestFallsBackToARealAccount() throws Exception {
        for (Actor other : List.of(member, trainer)) {
            withHeader(other, "MEMBER_1", get(EQUIPMENT)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
            withHeader(other, "TRAINER", get(OF_MEMBER + "/equipment", first.id)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
        }
        for (String value : List.of("", "member_1", "MEMBER_11", "MEMBER_1,MEMBER_2", owner.id, first.id)) {
            withHeader(owner, value, submit(EQUIPMENT, machine("1번", TENS))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SANDBOX_HEADER_INVALID"));
        }
        mvc.perform(get(EQUIPMENT)).andExpect(status().isUnauthorized());
        mvc.perform(get(EQUIPMENT).header(SandboxFilter.HEADER, "MEMBER_1")).andExpect(status().isUnauthorized());
        first.callWithOwnToken(get(EQUIPMENT)).andExpect(status().isUnauthorized());
        for (String closed : List.of("/api/weights", "/api/weight-admin", "/api/admin/weight/equipment")) {
            first.call(get(closed)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
        }

        first.call(submit(EQUIPMENT, machine("1번", TENS))).andExpect(status().isOk())
            .andExpect(header().string(SandboxFilter.HEADER, "MEMBER_1"));
        assertThat(read(first, EQUIPMENT)).hasSize(1);
        for (Actor other : List.of(owner, coach, second, member)) {
            assertThat(read(other, EQUIPMENT)).isEmpty();
        }
    }

    // ---------------------------------------------------------------- machines

    @Test
    void aMemberRegistersEachMachineAndTheWeightFollowsTheMachineInUse() throws Exception {
        train(first, 60);
        String tens = addMachine(first, machine("1번", TENS));
        String fives = addMachine(first, machine("2번", FIVES));
        assertThat(read(first, EQUIPMENT)).hasSize(2);

        assertThat(kg(recommend(first, tens))).isIn(TENS);
        assertThat(kg(recommend(first, fives))).isIn(FIVES);
        for (String chosen : List.of(fives, tens)) {
            first.call(post(EQUIPMENT + "/{id}/select", chosen)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(chosen)).andExpect(jsonPath("$.selected").value(true));
            for (JsonNode found : read(first, EQUIPMENT)) {
                assertThat(found.required("selected").asBoolean())
                    .isEqualTo(chosen.equals(found.required("id").asText()));
            }
            assertThat(kg(recommend(first, null))).as("The machine chosen last")
                .isIn(chosen.equals(tens) ? TENS : FIVES);
        }

        var changed = body(first.call(change(machine("3번", List.of(45.0, 55.0)), EQUIPMENT + "/{id}", fives))
            .andExpect(status().isOk()));
        assertThat(changed.required("alias").asText()).isEqualTo("3번");
        List<Double> weights = changed.required("weightsKg").valueStream().map(weight -> weight.asDouble()).toList();
        assertThat(weights).containsExactly(45.0, 55.0);
        assertThat(kg(recommend(first, fives))).isIn(45.0, 55.0);

        first.call(delete(EQUIPMENT + "/{id}", fives)).andExpect(status().isNoContent());
        assertThat(read(first, EQUIPMENT)).hasSize(1);
        first.call(submit(WEIGHT + "/recommend", question(fives))).andExpect(status().is4xxClientError());
    }

    // ---------------------------------------------------------------- nobody else's data

    @Test
    void machinesHistoryAndResultsAreUnreachableForEveryoneElse() throws Exception {
        Ready mine = prepare(first, 60);
        prepare(second, 64);
        String recommendation = recommend(first, mine.machine()).required("recommendationId").asText();
        first.call(submit(FEEDBACK, result(recommendation, "ACCEPTED"))).andExpect(status().isOk());

        var before = weightRows();
        for (Actor other : List.of(second, coach, owner, member, trainer)) {
            expectDenied(other.call(change(machine("훔친 이름", TENS), EQUIPMENT + "/{id}", mine.machine())));
            expectDenied(other.call(post(EQUIPMENT + "/{id}/select", mine.machine())));
            expectDenied(other.call(delete(EQUIPMENT + "/{id}", mine.machine())));
            expectDenied(other.call(submit(WEIGHT + "/recommend", question(mine.machine()))));
            expectDenied(other.call(submit(FEEDBACK, result(recommendation, "REJECTED"))));
            assertThat(read(other, FEEDBACK)).isEmpty();
            assertThat(read(other, EQUIPMENT).toString()).doesNotContain(mine.machine());
        }
        for (Actor other : List.of(first, second, owner, member, trainer)) {
            expectNoAccess(other, first.id);
        }
        // Neither trainer reaches a member on the other side of the sandbox, nor an account that does not exist.
        String nobody = UUID.randomUUID().toString();
        for (String unreachable : List.of(member.id, otherMember.id, owner.id, coach.id, nobody)) {
            expectNoAccess(coach, unreachable);
        }
        assertThat(weightRows()).as("Refused requests change nothing").isEqualTo(before);

        assertThat(liftedIn(recommend(first, null))).isNotEmpty().containsOnly(60.0);
        assertThat(liftedIn(recommend(second, null))).isNotEmpty().containsOnly(64.0);
    }

    // ---------------------------------------------------------------- sharing

    @Test
    void theTrainerSeesOnlyWhatEachMemberAllowedAndOnlyForThatMember() throws Exception {
        String shown = addMachine(first, machine("1번", TENS).put("sharedWithTrainer", true));
        addMachine(first, machine("2번", FIVES));
        addMachine(second, machine("3번", TENS));
        String workout = train(first, 60);
        String othersWorkout = train(second, 64);

        // Being connected is not enough, and the permission cannot be given without a shared workout.
        first.call(change(sharing(true, coach.id), SHARING)).andExpect(status().is4xxClientError());
        expectNoAccess(coach, first.id);

        // A shared workout opens the machines the member marked. Prescriptions and results stay a separate choice.
        shareWorkout(first, workout);
        expectOnlyMachine(first, shown);
        for (String part : List.of("/prescriptions", "/feedback")) {
            expectDenied(coach.call(get(OF_MEMBER + part, first.id)));
        }
        for (String wrong : List.of(trainer.id, second.id, owner.id, UUID.randomUUID().toString())) {
            first.call(change(sharing(true, wrong), SHARING)).andExpect(status().is4xxClientError());
            first.call(get(SHARING)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        }
        // A real member cannot name the sandbox trainer either.
        member.call(change(sharing(true, coach.id), SHARING)).andExpect(status().is4xxClientError());

        allowTrainer(first);
        first.call(get(SHARING)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.trainerId").value(coach.id));
        assertThat(read(coach, OF_MEMBER + "/prescriptions", first.id)).isEmpty();
        assertThat(read(coach, OF_MEMBER + "/feedback", first.id)).isEmpty();
        second.call(get(SHARING)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        expectNoAccess(coach, second.id);

        // The only connected trainer may be left out of the request.
        shareWorkout(second, othersWorkout);
        second.call(change(sharing(true, null), SHARING)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.trainerId").value(coach.id));
        assertThat(read(coach, OF_MEMBER + "/equipment", second.id)).as("Nothing was marked as shared").isEmpty();
        assertThat(read(coach, OF_MEMBER + "/prescriptions", second.id)).isEmpty();

        first.call(change(machine("1번", TENS), EQUIPMENT + "/{id}", shown)).andExpect(status().isOk());
        assertThat(read(coach, OF_MEMBER + "/equipment", first.id)).as("Unmarked again").isEmpty();
    }

    // ---------------------------------------------------------------- the trainer's limits

    @Test
    void theTrainersLimitBindsThatMembersWeightAndNobodyElses() throws Exception {
        Ready mine = prepare(first, 60);
        Ready theirs = prepare(second, 64);
        String fives = addMachine(first, machine("2번", FIVES));
        double free = kg(recommend(first, mine.machine()));
        assertThat(free).isGreaterThan(LIMIT);
        double othersFree = kg(recommend(second, theirs.machine()));
        assertThat(othersFree).isGreaterThan(LIMIT);

        var saved = body(coach.call(change(limit().put("note", "어깨 주의"), PRESCRIPTION, first.id, exerciseId))
            .andExpect(status().isOk()).andExpect(jsonPath("$.exerciseId").value(exerciseId))
            .andExpect(jsonPath("$.fixed").value(false)).andExpect(jsonPath("$.note").value("어깨 주의")));
        assertThat(saved.required("maxWeightKg").asDouble()).isEqualTo(LIMIT);
        assertThat(read(first, PRESCRIPTIONS)).hasSize(1);
        assertThat(read(coach, OF_MEMBER + "/prescriptions", first.id)).isEqualTo(read(first, PRESCRIPTIONS));
        assertThat(kg(recommend(first, mine.machine()))).isIn(TENS).isLessThanOrEqualTo(LIMIT);
        assertThat(kg(recommend(first, fives))).isIn(FIVES).isLessThanOrEqualTo(LIMIT);

        assertThat(read(second, PRESCRIPTIONS)).isEmpty();
        assertThat(read(coach, OF_MEMBER + "/prescriptions", second.id)).isEmpty();
        assertThat(kg(recommend(second, theirs.machine()))).isEqualTo(othersFree);

        // Neither member can write a prescription, and one that says nothing does not replace the limit.
        for (Persona persona : List.of(first, second)) {
            expectDenied(persona.call(change(limit(), PRESCRIPTION, first.id, exerciseId)));
            expectDenied(persona.call(delete(PRESCRIPTION, first.id, exerciseId)));
        }
        coach.call(change(json.createObjectNode().put("fixed", false), PRESCRIPTION, first.id, exerciseId))
            .andExpect(status().isBadRequest());
        assertThat(kg(recommend(first, mine.machine()))).isLessThanOrEqualTo(LIMIT);

        var fixed = json.createObjectNode().put("weightKg", 30).put("fixed", true);
        coach.call(change(fixed, PRESCRIPTION, first.id, exerciseId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.fixed").value(true));
        assertThat(kg(recommend(first, mine.machine()))).isEqualTo(30);

        coach.call(delete(PRESCRIPTION, first.id, exerciseId)).andExpect(status().isNoContent());
        assertThat(read(first, PRESCRIPTIONS)).isEmpty();
        assertThat(kg(recommend(first, mine.machine()))).isEqualTo(free);
    }

    // ---------------------------------------------------------------- withdrawal

    enum Withdrawal { WEIGHT_PERMISSION, WORKOUT_SHARE, SHARE_CONSENT, SENSITIVE_CONSENT, SERVICE_CONSENT, CONNECTION }

    @ParameterizedTest
    @EnumSource(Withdrawal.class)
    void anyWithdrawalStopsTheTrainerFromTheNextRequestOn(Withdrawal way) throws Exception {
        Ready mine = prepare(first, 60);
        Ready theirs = prepare(second, 64);
        for (Ready ready : List.of(mine, theirs)) {
            coach.call(change(limit(), PRESCRIPTION, ready.member().id, exerciseId)).andExpect(status().isOk());
            JsonNode limited = recommend(ready.member(), ready.machine());
            assertThat(kg(limited)).isLessThanOrEqualTo(LIMIT);
            ready.member().call(submit(FEEDBACK, result(limited.required("recommendationId").asText(), "ACCEPTED")))
                .andExpect(status().isOk());
            expectFullAccess(ready);
        }

        first.call(switch (way) {
            case WEIGHT_PERMISSION -> change(sharing(false, null), SHARING);
            case WORKOUT_SHARE -> delete(SHARES + "/{id}", mine.share());
            case SHARE_CONSENT -> delete(SHARES + "/links/{id}/consent", onlyLink(first));
            case SENSITIVE_CONSENT -> delete(PRIVACY + "SENSITIVE");
            case SERVICE_CONSENT -> delete(PRIVACY + "SERVICE");
            case CONNECTION -> delete(LINKS + "/{id}", onlyLink(first));
        }).andExpect(status().is2xxSuccessful());

        if (way == Withdrawal.WEIGHT_PERMISSION) {
            // The machines are shared by their own mark, so only what this permission opened is closed.
            for (String part : List.of("/prescriptions", "/feedback")) {
                expectDenied(coach.call(get(OF_MEMBER + part, first.id)));
            }
            expectDenied(coach.call(change(limit(), PRESCRIPTION, first.id, exerciseId)));
            expectDenied(coach.call(delete(PRESCRIPTION, first.id, exerciseId)));
        } else {
            expectNoAccess(coach, first.id);
        }
        first.call(get(SHARING)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        assertThat(read(first, PRESCRIPTIONS)).isEmpty();
        assertThat(kg(recommend(first, mine.machine()))).as("The former trainer's limit is gone").isGreaterThan(LIMIT);
        assertThat(read(first, FEEDBACK)).as("The member keeps the results").hasSize(1);

        expectFullAccess(theirs);
        assertThat(kg(recommend(second, theirs.machine()))).isLessThanOrEqualTo(LIMIT);
        // Turning it off always works, whatever has already ended.
        first.call(change(sharing(false, null), SHARING)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(false));
    }

    // ---------------------------------------------------------------- results and consent

    @Test
    void resultsNeedNoConsentAndAnalysisUsesOnlyTheConsentingMembersOwn() throws Exception {
        Ready mine = prepare(first, 60);
        Ready theirs = prepare(second, 64);
        JsonNode suggested = recommend(first, mine.machine());
        String id = suggested.required("recommendationId").asText();

        // First the decision, then what really happened. Sending it again keeps one result.
        first.call(submit(FEEDBACK, result(id, "MODIFIED").put("reason", "가볍게"))).andExpect(status().isOk());
        var actual = result(id, "MODIFIED").put("actualWeightKg", 50).put("actualReps", 8).put("actualRir", 2)
            .put("failed", false).put("setType", "WORKING").put("restSeconds", 90);
        for (int attempt = 0; attempt < 2; attempt++) {
            var stored = body(first.call(submit(FEEDBACK, actual)).andExpect(status().isOk()));
            assertThat(stored.required("exerciseId").asText()).isEqualTo(exerciseId);
            assertThat(stored.required("recommendedWeightKg").asDouble()).isEqualTo(kg(suggested));
            assertThat(stored.required("actualWeightKg").asDouble()).isEqualTo(50);
            assertThat(stored.required("recordedAt").asText()).isNotBlank();
        }
        assertThat(read(first, FEEDBACK)).hasSize(1);
        first.call(submit(FEEDBACK, result(UUID.randomUUID().toString(), "ACCEPTED"))).andExpect(status().isNotFound());
        first.call(submit(FEEDBACK, result(id, "MAYBE"))).andExpect(status().isBadRequest());

        var privacy = privacyConsents();
        for (Persona persona : List.of(first, second, coach)) {
            expectConsent(persona, false);
            assertThat(read(persona, ANALYTICS).required("count").asInt()).isZero();
        }
        first.call(change(json.createObjectNode().put("enabled", "true"), CONSENT)).andExpect(status().isBadRequest());
        expectConsent(first, false);

        first.call(change(json.createObjectNode().put("enabled", true), CONSENT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true));
        String accepted = recommend(first, mine.machine()).required("recommendationId").asText();
        first.call(submit(FEEDBACK, result(accepted, "ACCEPTED"))).andExpect(status().isOk());
        String rejected = recommend(second, theirs.machine()).required("recommendationId").asText();
        second.call(submit(FEEDBACK, result(rejected, "REJECTED"))).andExpect(status().isOk());

        var analysis = read(first, ANALYTICS);
        assertThat(analysis.required("adopted").asInt()).isOne();
        assertThat(analysis.required("rejected").asInt()).as("The other member's result").isZero();
        assertThat(analysis.required("byEquipment")).hasSize(1);
        assertThat(analysis.required("byEquipment").required(0).required("equipmentId").asText())
            .isEqualTo(mine.machine());
        assertThat(analysis.toString()).as("Numbers only").doesNotContain("가볍게", GYM);
        for (Persona persona : List.of(second, coach)) {
            expectConsent(persona, false);
            assertThat(read(persona, ANALYTICS).required("count").asInt()).isZero();
        }
        assertThat(read(coach, OF_MEMBER + "/feedback", first.id)).hasSize(2);
        assertThat(read(coach, OF_MEMBER + "/feedback", second.id)).hasSize(1);

        first.call(change(json.createObjectNode().put("enabled", false), CONSENT)).andExpect(status().isOk());
        expectConsent(first, false);
        assertThat(read(first, ANALYTICS).required("count").asInt()).isZero();
        assertThat(read(first, FEEDBACK)).as("Results do not depend on the consent").hasSize(2);
        assertThat(privacyConsents()).as("This consent never stands in for another").isEqualTo(privacy);
    }

    // ---------------------------------------------------------------- helpers

    private record Ready(Persona member, String machine, String share) {
    }

    /** Trained, with one machine marked for the trainer, the last workout shared and the trainer allowed. */
    private Ready prepare(Persona persona, int weightKg) throws Exception {
        String share = shareWorkout(persona, train(persona, weightKg));
        String machine = addMachine(persona, machine("1번", TENS).put("sharedWithTrainer", true).put("selected", true));
        allowTrainer(persona);
        return new Ready(persona, machine, share);
    }

    /** Three earlier sessions at one weight, so the recommendation has a clear starting point. Returns the last one. */
    private String train(Persona persona, int weightKg) throws Exception {
        String last = null;
        for (int daysAgo : List.of(9, 6, 3)) {
            var workout = json.createObjectNode().put("workoutDate", today().minusDays(daysAgo).toString())
                .put("sessionNote", PRIVATE_NOTE);
            var sets = workout.putArray("sets");
            for (int index = 1; index <= 2; index++) {
                sets.addObject().put("exerciseOrder", 1).put("exerciseId", exerciseId)
                    .put("exerciseNameSnapshot", EXERCISE).put("setIndex", index).put("weightKg", weightKg)
                    .put("reps", 8).put("rir", 2).put("setNote", PRIVATE_NOTE);
            }
            last = body(persona.call(submit("/api/workouts", workout)).andExpect(status().isCreated()))
                .required("id").asText();
        }
        return last;
    }

    private ObjectNode machine(String alias, List<Double> weights) {
        var machine = json.createObjectNode().put("gymName", GYM).put("alias", alias).put("exerciseId", exerciseId)
            .put("unitKg", 10).put("sharedWithTrainer", false);
        var list = machine.putArray("weightsKg");
        weights.forEach(weight -> list.add(weight.doubleValue()));
        return machine;
    }

    private String addMachine(Persona persona, ObjectNode machine) throws Exception {
        var saved = body(persona.call(submit(EQUIPMENT, machine)).andExpect(status().isOk()));
        expectNoPersonalDetails(saved);
        return saved.required("id").asText();
    }

    /** The real steps on the member's screen: sensitive consent, consent for this trainer, preview, approval. */
    private String shareWorkout(Persona persona, String workout) throws Exception {
        persona.call(change(json.createObjectNode().put("version", ConsentPurpose.SENSITIVE.version())
            .put("confirmed", true), PRIVACY + "SENSITIVE")).andExpect(status().isOk());
        String link = onlyLink(persona);
        String consent = SHARES + "/links/" + link + "/consent";
        var notice = body(persona.call(get(consent)).andExpect(status().isOk()));
        ObjectNode agreed = json.createObjectNode().put("confirmed", true);
        agreed.set("noticeVersion", notice.required("noticeVersion"));
        persona.call(change(agreed, consent)).andExpect(status().isOk());

        var item = json.createObjectNode().put("linkId", link).put("itemType", "WORKOUT").put("itemId", workout);
        var preview = body(persona.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        item.put("confirmed", true);
        item.set("noticeVersion", preview.required("noticeVersion"));
        item.set("previewHash", preview.required("previewHash"));
        return body(persona.call(submit(SHARES, item)).andExpect(status().isOk())).required("shareId").asText();
    }

    private ObjectNode sharing(boolean enabled, String trainerId) {
        var sharing = json.createObjectNode().put("enabled", enabled);
        return trainerId == null ? sharing : sharing.put("trainerId", trainerId);
    }

    private void allowTrainer(Persona persona) throws Exception {
        persona.call(change(sharing(true, coach.id), SHARING)).andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.trainerId").value(coach.id));
    }

    private ObjectNode limit() {
        return json.createObjectNode().put("maxWeightKg", LIMIT);
    }

    private ObjectNode result(String recommendationId, String decision) {
        return json.createObjectNode().put("recommendationId", recommendationId).put("decision", decision);
    }

    /** @param equipmentId null leaves it out, which means the machine selected for this exercise */
    private ObjectNode question(String equipmentId) {
        var question = json.createObjectNode().put("exerciseId", exerciseId).put("exerciseName", EXERCISE)
            .put("setIndex", 1).put("targetReps", 8).put("targetRir", 2);
        return equipmentId == null ? question : question.put("equipmentId", equipmentId);
    }

    private JsonNode recommend(Persona persona, String equipmentId) throws Exception {
        var answer = body(persona.call(submit(WEIGHT + "/recommend", question(equipmentId))).andExpect(status().isOk())
            .andExpect(header().string(SandboxFilter.HEADER, persona.key.name())));
        assertThat(answer.required("exerciseId").asText()).isEqualTo(exerciseId);
        assertThat(answer.required("recommendationId").asText()).isNotBlank();
        assertThat(answer.required("confidence").asText()).isIn("HIGH", "MEDIUM", "LOW");
        assertThat(answer.required("reasons").isArray()).isTrue();
        assertThat(answer.required("version").asText()).isNotBlank();
        assertThat(answer.required("exploration").isBoolean()).isTrue();
        assertThat(answer.required("blocked").asBoolean()).isFalse();
        assertThat(answer.required("weightKg").isNumber()).as("A weight for a trained exercise: %s", answer).isTrue();
        expectNoPersonalDetails(answer);
        return answer;
    }

    private static double kg(JsonNode recommendation) {
        return recommendation.required("weightKg").asDouble();
    }

    private static List<Double> liftedIn(JsonNode recommendation) {
        return recommendation.required("recent").valueStream().map(set -> set.required("weightKg").asDouble()).toList();
    }

    private static MockHttpServletRequestBuilder change(ObjectNode content, String url, Object... variables) {
        return put(url, variables).contentType(MediaType.APPLICATION_JSON).content(content.toString());
    }

    private JsonNode read(Actor actor, String url, Object... variables) throws Exception {
        var answer = body(actor.call(get(url, variables)).andExpect(status().isOk()));
        expectNoPersonalDetails(answer);
        return answer;
    }

    /** No weight answer names an account or a private workout note. Only /sharing names the trainer, by contract. */
    private void expectNoPersonalDetails(JsonNode answer) {
        assertThat(answer.toString()).doesNotContain(owner.id, coach.id, first.id, second.id, member.id, trainer.id,
            PRIVATE_NOTE, "sandbox.fitcore.invalid");
    }

    private void expectConsent(Persona persona, boolean enabled) throws Exception {
        persona.call(get(CONSENT)).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(enabled));
    }

    private void expectOnlyMachine(Persona persona, String machine) throws Exception {
        var shared = read(coach, OF_MEMBER + "/equipment", persona.id);
        assertThat(shared).hasSize(1);
        assertThat(shared.required(0).required("id").asText()).isEqualTo(machine);
        assertThat(shared.required(0).required("sharedWithTrainer").asBoolean()).isTrue();
    }

    private void expectFullAccess(Ready ready) throws Exception {
        expectOnlyMachine(ready.member(), ready.machine());
        assertThat(read(coach, OF_MEMBER + "/prescriptions", ready.member().id)).hasSize(1);
        assertThat(read(coach, OF_MEMBER + "/feedback", ready.member().id)).hasSize(1);
    }

    private void expectNoAccess(Actor actor, String memberId) throws Exception {
        for (String part : List.of("/equipment", "/prescriptions", "/feedback")) {
            expectDenied(actor.call(get(OF_MEMBER + part, memberId)));
        }
        expectDenied(actor.call(change(limit(), PRESCRIPTION, memberId, exerciseId)));
        expectDenied(actor.call(delete(PRESCRIPTION, memberId, exerciseId)));
    }

    /** The modules answer 403 or 404. Neither may say anything about what was asked for. */
    private static void expectDenied(ResultActions result) throws Exception {
        var response = result.andReturn().getResponse();
        assertThat(response.getStatus()).isIn(403, 404);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).doesNotContain(GYM, PRIVATE_NOTE, "weightsKg",
            "maxWeightKg", "actualWeightKg");
    }

    private Map<String, List<String>> weightRows() {
        Map<String, List<String>> rows = allRows();
        rows.keySet().removeIf(table -> !table.toLowerCase().startsWith("weight_"));
        assertThat(rows.values()).anyMatch(found -> !found.isEmpty());
        return rows;
    }

    /** Rows that name the owner or a real account and no persona. The sandbox's own rows also name their owner. */
    private Map<String, List<String>> outsiderRows() {
        Map<String, List<String>> rows = new TreeMap<>(
            rows(List.of(owner.id, trainer.id, otherTrainer.id, member.id, otherMember.id), true));
        rows.replaceAll((table, found) -> found.stream()
            .filter(row -> personaIds().stream().noneMatch(row::contains)).toList());
        return rows;
    }

    private List<Map<String, Object>> privacyConsents() {
        return jdbc.queryForList("SELECT c.user_id, c.purpose, c.granted FROM trainer_privacy_consents c"
            + " JOIN user_profiles u ON u.user_id = c.user_id WHERE u.sandbox_owner_id = ?"
            + " ORDER BY c.user_id, c.purpose", owner.id);
    }
}
