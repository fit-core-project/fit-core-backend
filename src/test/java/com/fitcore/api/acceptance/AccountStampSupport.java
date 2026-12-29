package com.fitcore.api.acceptance;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;

import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * An account's updated_at moves when the account is edited, and only then.
 *
 * <p>Hibernate compares a JSON column by the equals of its elements. Without a value equality every loaded account looks
 * edited, so any request that reads it in a writable transaction writes the whole row back.
 */
@TestPropertySource(properties = {
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
abstract class AccountStampSupport extends SandboxJourneySupport {
    /** updated_at has whole seconds. An old time shows a rewrite whatever second the test runs in. */
    private static final String OLD = "2026-01-01 00:00:00";
    private static final String WORKOUTS = "/api/workouts";
    /** Catalog rows with a different primary muscle: chest and biceps. */
    private static final String PUSH_UP = "47";
    private static final String HAMMER_CURL = "4";

    @Autowired TransactionTemplate transaction;
    @Autowired SessionFactory hibernate;

    /** One JSON column at a time, filled the way a user fills it. */
    enum Filled {
        NOTHING(null),
        STRINGS("""
            {"availableDays":["MON"],"equipmentAccess":["BARBELL"],"preferredExerciseIds":["47"],
             "unpreferredExerciseIds":["4"]}"""),
        PAIN_AREAS("""
            {"painAreas":[{"area":"knee","note":"synthetic"}]}"""),
        STRENGTH_BASELINE("""
            {"strengthBaseline":[{"exerciseId":"47","exerciseNameSnapshot":"push-up","workingWeightKg":60.50,"reps":5}]}"""),
        BODY_COMPOSITION("""
            {"bodyCompositionSnapshot":[{"measuredAt":"2026-06-01","inBodyScore":80,"source":"manual",
             "sourceVendor":"synthetic","bodyWeightKg":70.0,"skeletalMuscleMassKg":30.0,"bodyFatMassKg":14.0,
             "bodyFatPct":20.0,"fatFreeMassKg":56.0,"waistHipRatio":0.8,"visceralFatLevel":5}]}"""),
        /** Not part of the profile form: a manual workout record writes it. */
        DOMS(null);

        final String profile;

        Filled(String profile) {
            this.profile = profile;
        }
    }

    // ---------------------------------------------------------------- reading is not editing

    @ParameterizedTest
    @EnumSource
    void readingOutsideTheSandboxLeavesTheAccountAlone(Filled filled) throws Exception {
        connect(trainer, member);
        fill(member, filled);
        assertThat(rewrites(member)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource
    void readingInsideTheSandboxLeavesTheAccountAlone(Filled filled) throws Exception {
        fill(first, filled);
        assertThat(rewrites(first)).isEmpty();
    }

    /** The reported journey: real accounts with manual records, and the owner using the sandbox next to them. */
    @Test
    void usingTheSandboxNextToManualRecordsRewritesNoRealAccount() throws Exception {
        for (Actor actor : List.of(owner, member)) {
            actor.call(postJson(DIET_LOGS, meals())).andExpect(status().isCreated());
            logWorkout(actor, today(), PUSH_UP);
        }
        age();
        var realRows = rows(personaIds(), false);
        List<String> rewritten = new ArrayList<>();
        for (Persona persona : List.of(first, second)) {
            rewritten.addAll(watch("sandbox diet", () ->
                persona.call(postJson(DIET_LOGS, meals())).andExpect(status().isCreated()), owner, member));
            rewritten.addAll(watch("sandbox workout", () -> logWorkout(persona, today(), PUSH_UP), owner, member));
            rewritten.addAll(watch("sandbox consent", () -> agree(persona), owner, member));
        }
        rewritten.addAll(watch("sandbox reset", () -> reset().andExpect(status().isOk()), owner, member));
        for (Actor actor : List.of(owner, member)) {
            for (String url : List.of(PROFILE, WORKOUTS + "/recent")) {
                rewritten.addAll(watch("GET " + url, () -> actor.call(get(url)).andExpect(status().isOk()), owner, member));
            }
        }
        assertThat(rewritten).isEmpty();
        assertThat(rows(personaIds(), false)).as("Nothing outside the sandbox changed").isEqualTo(realRows);
    }

    /** The workout itself is a new record, but the soreness it leaves is already in the account. */
    @Test
    void repeatingTodaysWorkoutLeavesTheAccountAlone() throws Exception {
        List<String> rewritten = new ArrayList<>();
        for (Actor actor : List.of(member, first)) {
            logWorkout(actor, today(), PUSH_UP);
            rewritten.addAll(watch("POST " + WORKOUTS + " again", () -> logWorkout(actor, today(), PUSH_UP), actor, owner));
        }
        assertThat(rewritten).isEmpty();
    }

    /** The rewrite sets every column, so a request that only read the account would put back what it had read. */
    @Test
    void aReaderDoesNotUndoAnEditCommittedMeanwhile() throws Exception {
        for (Filled filled : List.of(Filled.DOMS, Filled.BODY_COMPOSITION)) {
            fill(member, filled);
            String edited = "edited while reading " + filled;
            var separately = new TransactionTemplate(transaction.getTransactionManager());
            separately.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            transaction.executeWithoutResult(reading -> {
                users.findById(member.id).orElseThrow();
                separately.executeWithoutResult(editing ->
                    jdbc.update("UPDATE user_profiles SET notes = ? WHERE user_id = ?", edited, member.id));
            });
            assertThat(row(member).get("notes")).isEqualTo(edited);
        }
    }

    // ---------------------------------------------------------------- editing still is

    @Test
    void everyFieldOfEveryJsonElementIsStillSavedWhenItAloneChanges() throws Exception {
        for (Filled filled : List.of(Filled.PAIN_AREAS, Filled.STRENGTH_BASELINE, Filled.BODY_COMPOSITION, Filled.DOMS)) {
            fill(member, filled);
        }
        assertEveryFieldIsSaved("doms", UserProfileEntity::getDoms);
        assertEveryFieldIsSaved("body_composition_snapshot", UserProfileEntity::getBodyCompositionSnapshot);
        assertEveryFieldIsSaved("pain_areas", UserProfileEntity::getPainAreas);
        assertEveryFieldIsSaved("strength_baseline", UserProfileEntity::getStrengthBaseline);
    }

    @Test
    void anotherWorkoutOrProfileEditStillMovesTheStamp() throws Exception {
        for (Actor actor : List.of(member, first)) {
            logWorkout(actor, today().minusDays(1), PUSH_UP);
            // Only the date of the one entry changes, then only the number of entries.
            assertThat(watch("later", () -> logWorkout(actor, today(), PUSH_UP), actor)).hasSize(1);
            assertThat(doms(actor)).isEqualTo(Map.of("chest", today().toString()));
            assertThat(watch("other muscle", () -> logWorkout(actor, today(), HAMMER_CURL), actor)).hasSize(1);
            assertThat(doms(actor)).isEqualTo(Map.of("chest", today().toString(), "biceps", today().toString()));

            fill(actor, Filled.BODY_COMPOSITION);
            ObjectNode heavier = (ObjectNode) json.readTree(Filled.BODY_COMPOSITION.profile);
            ((ObjectNode) heavier.required("bodyCompositionSnapshot").get(0)).put("bodyWeightKg", 71.5);
            assertThat(watch("weight", () -> save(actor, heavier), actor)).hasSize(1);
            JsonNode stored = body(actor.call(get(PROFILE)).andExpect(status().isOk()));
            assertThat(stored.required("bodyCompositionSnapshot").get(0).required("bodyWeightKg").asDouble()).isEqualTo(71.5);
            assertThat(stored.required("doms")).hasSize(2);
            assertThat(watch("clear", () -> save(actor, json.createObjectNode().set("bodyCompositionSnapshot",
                json.createArrayNode())), actor)).hasSize(1);
            assertThat(json(actor, "body_composition_snapshot")).isEmpty();
        }
    }

    /** Edits one field of the managed element in place, so nothing but the comparison itself can notice it. */
    private void assertEveryFieldIsSaved(String column, Function<UserProfileEntity, List<?>> elements) throws Exception {
        Class<?> type = transaction.execute(tx -> elements.apply(users.findById(member.id).orElseThrow()).getFirst().getClass());
        List<Field> fields = Arrays.stream(type.getDeclaredFields())
            .filter(field -> !Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()).toList();
        assertThat(fields).isNotEmpty();
        for (Field field : fields) {
            JsonNode before = json(member, column);
            Object value = other(field.getType());
            assertThat(watch(column + "." + field.getName(), () -> transaction.executeWithoutResult(tx ->
                ReflectionTestUtils.setField(elements.apply(users.findById(member.id).orElseThrow()).getFirst(),
                    field.getName(), value)), member)).as(column + "." + field.getName()).hasSize(1);
            ObjectNode expected = before.get(0).deepCopy();
            JsonNode saved = json(member, column).get(0);
            assertThat(text(saved.required(field.getName()))).isEqualTo(value.toString());
            expected.set(field.getName(), saved.required(field.getName()));
            assertThat(saved).as("Only this field changed").isEqualTo(expected);
        }
    }

    private static Object other(Class<?> type) {
        if (type == String.class) return "changed";
        if (type == LocalDate.class) return LocalDate.of(2026, 2, 3);
        if (type == Integer.class) return 7;
        if (type == Double.class) return 33.5;
        if (type == java.math.BigDecimal.class) return new java.math.BigDecimal("33.5");
        throw new AssertionError("Add a value for " + type);
    }

    // ---------------------------------------------------------------- watching

    interface Step {
        void run() throws Exception;
    }

    private void age() {
        jdbc.update("UPDATE user_profiles SET updated_at = ?", OLD);
    }

    /** Runs one step from an old stamp. @return one line for each watched account whose row it changed */
    private List<String> watch(String step, Step action, Actor... accounts) throws Exception {
        age();
        Map<String, Map<String, Object>> before = new TreeMap<>();
        for (Actor account : accounts) before.put(account.id, row(account));
        var statistics = hibernate.getStatistics();
        statistics.setStatisticsEnabled(true);
        long updates = statistics.getEntityStatistics(UserProfileEntity.class.getName()).getUpdateCount();
        action.run();
        updates = statistics.getEntityStatistics(UserProfileEntity.class.getName()).getUpdateCount() - updates;

        List<String> changed = new ArrayList<>();
        for (Actor account : accounts) {
            var after = row(account);
            var columns = after.keySet().stream()
                .filter(column -> !after.get(column).equals(before.get(account.id).get(column))).toList();
            if (!columns.isEmpty()) {
                changed.add(step + ": " + name(account) + " " + columns + ", Hibernate account updates " + updates);
            }
        }
        return changed;
    }

    /** Requests that load the account without editing it, first the pure reads and then writes to other tables. */
    private List<String> rewrites(Actor actor) throws Exception {
        List<String> changed = new ArrayList<>();
        for (String url : List.of(PROFILE, "/api/users/condition", "/api/users/preferences", WORKOUTS + "/recent",
            WORKOUTS + "/attendance", "/api/trainer/privacy/consents", LINKS)) {
            changed.addAll(watch("GET " + url, () -> actor.call(get(url)).andExpect(status().isOk()), actor, owner));
        }
        changed.addAll(watch("POST " + DIET_LOGS, () ->
            actor.call(postJson(DIET_LOGS, meals())).andExpect(status().isCreated()), actor, owner));
        // Too old to be today's soreness, so it does not edit the account.
        changed.addAll(watch("POST " + WORKOUTS + " (backfill)", () ->
            logWorkout(actor, today().minusDays(5), PUSH_UP), actor, owner));
        changed.addAll(watch("PUT consent", () -> agree(actor), actor, owner));
        return changed;
    }

    private String name(Actor account) {
        return account == owner ? "owner" : account == member ? "member" : ((Persona) account).key.name();
    }

    private Map<String, Object> row(Actor account) {
        return jdbc.queryForObject("SELECT * FROM user_profiles WHERE user_id = ?", (rs, index) -> {
            Map<String, Object> row = new TreeMap<>();
            for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                row.put(rs.getMetaData().getColumnName(column).toLowerCase(), String.valueOf(rs.getString(column)));
            }
            return row;
        }, account.id);
    }

    private JsonNode json(Actor account, String column) throws Exception {
        return json.readTree(row(account).get(column).toString());
    }

    private Map<String, String> doms(Actor account) throws Exception {
        Map<String, String> doms = new TreeMap<>();
        json(account, "doms").forEach(entry ->
            doms.put(entry.required("bodyPart").asText(), text(entry.required("recordedAt"))));
        return doms;
    }

    /** Hibernate stores a date without its own format as [year, month, day]. */
    private static String text(JsonNode value) {
        return value.isArray()
            ? LocalDate.of(value.get(0).asInt(), value.get(1).asInt(), value.get(2).asInt()).toString() : value.asText();
    }

    // ---------------------------------------------------------------- requests

    private void fill(Actor actor, Filled filled) throws Exception {
        if (filled == Filled.DOMS) {
            logWorkout(actor, today(), PUSH_UP);
            assertThat(doms(actor)).containsOnlyKeys("chest");
        } else if (filled.profile != null) {
            save(actor, json.readTree(filled.profile));
        }
    }

    private void save(Actor actor, JsonNode profile) throws Exception {
        actor.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(profile.toString()))
            .andExpect(status().isOk());
    }

    private void agree(Actor actor) throws Exception {
        actor.call(put("/api/trainer/privacy/consents/SENSITIVE").contentType(MediaType.APPLICATION_JSON)
            .content(json.createObjectNode().put("confirmed", true)
                .put("version", ConsentPurpose.SENSITIVE.version()).toString())).andExpect(status().isOk());
    }

    private void logWorkout(Actor actor, LocalDate date, String exercise) throws Exception {
        ObjectNode workout = json.createObjectNode().put("workoutDate", date.toString()).put("durationMin", 40);
        workout.putArray("sets").addObject().put("exerciseOrder", 1).put("exerciseId", exercise)
            .put("exerciseNameSnapshot", "synthetic").put("setIndex", 1).put("reps", 10);
        actor.call(postJson(WORKOUTS, workout)).andExpect(status().isCreated());
    }

    private JsonNode meals() {
        return json.createArrayNode().add(json.createObjectNode().put("logDate", today().toString())
            .put("foodName", "chicken").put("source", "manual").put("kcal", 330));
    }

    private static MockHttpServletRequestBuilder postJson(String url, JsonNode content) {
        return post(url).contentType(MediaType.APPLICATION_JSON).content(content.toString());
    }
}
