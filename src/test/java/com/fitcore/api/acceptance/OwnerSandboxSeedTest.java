package com.fitcore.api.acceptance;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Seeding the owner's sandbox through the real filter chain, consent and share services and committed H2 rows. What the
 * fixtures themselves write is theirs to test, so nothing here depends on it.
 */
@TestPropertySource(properties = {
    "fit.trainer.help.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    // MariaDB's default. It exposes a check that re-reads a stale snapshot after waiting for a lock.
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
class OwnerSandboxSeedTest extends SandboxJourneySupport {
    private static final String SEED = SANDBOX + "/seed";
    private static final String MARKER = "trainer_sandbox_coach_fixture";
    private static final String NOT_READY = "SANDBOX_NOT_READY";
    private static final String CONFLICT = "SANDBOX_SEED_CONFLICT";

    @Autowired TransactionTemplate transaction;
    @Autowired WithdrawnUserDataPurger purger;

    // ---------------------------------------------------------------- who and how

    @Test
    void nobodyButTheOwnersOwnLoginCanSeed() throws Exception {
        expandedAccounts();
        owner.call(submit("/api/admin/accounts/" + otherMember.id + "/role",
            json.createObjectNode().put("role", "ADMIN"))).andExpect(status().isNoContent());
        var login = socialAccounts.findByUserUserId(otherMember.id).getFirst();
        Actor delegate = new Actor(users.findById(otherMember.id).orElseThrow(), login.getId());
        Actor unnamedOwnerLogin = new Actor(users.findById(owner.id).orElseThrow(), null);

        var before = allRows();
        for (Actor other : List.of(member, trainer, delegate, unnamedOwnerLogin)) {
            other.call(post(SEED)).andExpect(status().isForbidden());
        }
        for (Persona persona : List.of(coach, first)) {
            withToken(personaToken(persona.key), post(SEED)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
            persona.callWithOwnToken(post(SEED)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post(SEED)).andExpect(status().isUnauthorized());
        assertThat(allRows()).isEqualTo(before);
    }

    @Test
    void anythingSentWithTheRequestIsRefused() throws Exception {
        expandedAccounts();
        var before = allRows();
        String identity = "{\"ownerId\":\"" + member.id + "\"}";
        List<MockHttpServletRequestBuilder> payloads = List.of(
            post(SEED).contentType(MediaType.APPLICATION_JSON).content(identity),
            post(SEED).contentType(MediaType.APPLICATION_JSON).content("{}"),
            post(SEED).contentType(MediaType.TEXT_PLAIN).content(" "),
            post(SEED).content("x"),
            post(SEED).contentType(MediaType.APPLICATION_FORM_URLENCODED).content("ownerId=" + member.id),
            post(SEED).queryParam("ownerId", member.id),
            post(SEED).queryParam("baseDate", "2020-01-01"));
        for (MockHttpServletRequestBuilder payload : payloads) {
            owner.call(payload).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SANDBOX_SEED_PAYLOAD"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
        }
        assertThat(allRows()).isEqualTo(before);
    }

    // ---------------------------------------------------------------- creating once

    @Test
    void theFirstRequestCreatesAndSharesOnlyForTheFirstEightMembers() throws Exception {
        Map<String, String> ids = expandedAccounts();
        saveRoutine(first);
        saveRoutine(second);
        var routines = jdbc.queryForList("SELECT * FROM routine_finals ORDER BY routine_final_id");
        String realLink = connect(trainer, member);
        List<String> real = List.of(member.id, otherMember.id, trainer.id, otherTrainer.id);
        var realRows = rows(real, true);
        var others = rows(ids.values(), false);

        // A client that always names JSON still sends no body.
        var answer = owner.call(post(SEED).contentType(MediaType.APPLICATION_JSON)).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
        assertThat(body(answer)).isEqualTo(answer("CREATED", today()));

        assertThat(rows(real, true)).as("Nothing was written for a real account").isEqualTo(realRows);
        // Child rows such as workout sets do not name their account, so the fixtures may add some here.
        var after = rows(ids.values(), false);
        others.forEach((table, kept) -> assertThat(after.get(table)).as(table).containsAll(kept));
        assertThat(jdbc.queryForList("SELECT * FROM routine_finals ORDER BY routine_final_id")).containsAll(routines);
        List<String> shared = members(ids, 1, 8);
        assertThat(jdbc.queryForList("SELECT user_id FROM trainer_privacy_consents WHERE purpose = 'SENSITIVE'"
            + " AND granted = 1 AND notice_version = '" + ConsentPurpose.SENSITIVE.version() + "'", String.class))
            .filteredOn(ids::containsValue).containsExactlyInAnyOrderElementsOf(shared);
        assertThat(jdbc.queryForList("SELECT member_id FROM trainer_share_consents WHERE trainer_id = ?"
            + " AND ended_at IS NULL AND active_link_id = link_id", String.class, coach.id))
            .containsExactlyInAnyOrderElementsOf(shared);
        for (String hidden : members(ids, 9, 10)) {
            assertThat(jdbc.queryForList("SELECT purpose FROM trainer_privacy_consents WHERE user_id = ?",
                String.class, hidden)).containsExactly("SERVICE");
        }
        first.call(get("/api/trainer/shares/links/" + onlyLink(first) + "/consent")).andExpect(status().isOk())
            .andExpect(jsonPath("$.granted").value(true)).andExpect(jsonPath("$.sensitiveAllowed").value(true));
        assertThat(jdbc.queryForMap("SELECT fixture_version, base_date FROM " + MARKER + " WHERE trainer_id = ?",
            coach.id).values().stream().map(Object::toString)).containsExactly("coach-1", today().toString());
        member.call(get(LINKS)).andExpect(jsonPath("$[0].linkId").value(realLink));
    }

    @Test
    void repeatingKeepsEverythingTheOwnerChangedAfterwards() throws Exception {
        expandedAccounts();
        owner.call(post(SEED)).andExpect(status().isOk());
        LocalDate seededOn = LocalDate.of(2026, 1, 2);
        jdbc.update("UPDATE " + MARKER + " SET base_date = ? WHERE trainer_id = ?", seededOn, coach.id);
        first.call(delete("/api/trainer/shares/links/" + onlyLink(first) + "/consent"))
            .andExpect(status().isNoContent());
        first.call(delete("/api/trainer/privacy/consents/SENSITIVE")).andExpect(status().isOk());
        first.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content("{\"bodyWeightKg\":71.5}"))
            .andExpect(status().isOk());
        saveRoutine(second);
        coach.call(delete(LINKS + "/{id}", onlyLink(second))).andExpect(status().isNoContent());

        var before = allRows();
        for (int i = 0; i < 2; i++) {
            assertThat(body(owner.call(post(SEED)).andExpect(status().isOk()))).isEqualTo(answer("EXISTS", seededOn));
        }
        assertThat(allRows()).isEqualTo(before);

        // Data of another version may not match what this version would have written.
        jdbc.update("UPDATE " + MARKER + " SET fixture_version = 'coach-0' WHERE trainer_id = ?", coach.id);
        before = allRows();
        refused(CONFLICT);
        assertThat(allRows()).isEqualTo(before);
    }

    @Test
    void simultaneousRequestsCreateOnce() throws Exception {
        Map<String, String> ids = expandedAccounts();
        var barrier = new CyclicBarrier(2);
        Callable<String> seed = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            ResultActions answer = owner.call(post(SEED));
            // H2 stops waiting for the owner row after a moment. The answer then says to try again.
            for (int i = 0; i < 10 && answer.andReturn().getResponse().getContentAsString().contains("SANDBOX_BUSY"); i++) {
                answer = owner.call(post(SEED));
            }
            return body(answer.andExpect(status().isOk())).required("status").asText();
        };
        List<String> outcomes = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (var outcome : pool.invokeAll(List.of(seed, seed), 30, TimeUnit.SECONDS)) {
                outcomes.add(outcome.get());
            }
        }
        assertThat(outcomes).containsExactlyInAnyOrder("CREATED", "EXISTS");
        assertThat(jdbc.queryForList("SELECT user_id FROM trainer_privacy_consent_audit WHERE purpose = 'SENSITIVE'",
            String.class)).filteredOn(ids::containsValue).containsExactlyInAnyOrderElementsOf(members(ids, 1, 8));
    }

    // ---------------------------------------------------------------- refusing

    @Test
    void aSandboxWithoutAllTenMembersIsNotReady() throws Exception {
        Map<String, String> ids = expandedAccounts();
        // One missing, then only the first two members, as before V36.
        for (List<String> missing : List.of(members(ids, 10, 10), members(ids, 3, 9))) {
            readCommitted(() -> missing.forEach(id ->
                assertThat(jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", id)).isOne()));
            var before = allRows();
            refused(NOT_READY);
            assertThat(allRows()).isEqualTo(before);
        }

        Actor next = registerOperator();
        var before = allRows();
        next.call(post(SEED)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(NOT_READY));
        assertThat(allRows()).isEqualTo(before);
    }

    /** Each case is undone before the next one, and the last request succeeds: the case alone caused its refusal. */
    @Test
    void anyEarlierRecordOrInvalidAccountRefusesAndNothingChanges() throws Exception {
        Map<String, String> ids = expandedAccounts();
        String second = ids.get("MEMBER_2");
        String tenth = ids.get("MEMBER_10");
        String link = jdbc.queryForObject("SELECT link_id FROM trainer_links WHERE member_id = ?", String.class, tenth);
        String routine = saveRoutine(trainer);

        Map<String, Case> cases = new LinkedHashMap<>();
        cases.put("workout", inserted("workout_sessions", "workout_session_id, user_id, workout_date",
            "RANDOM_UUID(), ?, CURRENT_DATE", tenth));
        cases.put("diet", inserted("diet_logs", "id, user_id, log_date, food_name, kcal, source",
            "RANDOM_UUID(), ?, CURRENT_DATE, 'synthetic', 1, 'manual'", second));
        cases.put("deleted diet", inserted("diet_logs", "id, user_id, log_date, food_name, kcal, source, is_deleted",
            "RANDOM_UUID(), ?, CURRENT_DATE, 'synthetic', 1, 'manual', 1", second));
        cases.put("target", inserted("nutrition_targets", "id, user_id", "RANDOM_UUID(), ?", tenth));
        cases.put("PT appointment", inserted("trainer_pt_appointments", "appointment_id, link_id, trainer_id, member_id,"
            + " appointment_date, start_time, end_time, status, version, created_at, updated_at", "RANDOM_UUID(), ?, ?, ?,"
            + " CURRENT_DATE, '10:00', '11:00', 'CANCELLED', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP",
            link, coach.id, tenth));
        cases.put("PT session", inserted("trainer_pt_session_events", "event_id, link_id, ledger_version, request_id,"
            + " member_id, trainer_id, kind, quantity, deducted, created_at", "RANDOM_UUID(), ?, 1, RANDOM_UUID(), ?, ?,"
            + " 'GRANT', 10, 0, CURRENT_TIMESTAMP", link, tenth, coach.id));
        for (String purpose : List.of("SENSITIVE", "QUALITY")) {
            cases.put("withdrawn " + purpose, inserted("trainer_privacy_consents", "user_id, purpose, notice_version",
                "?, '" + purpose + "', ''", second));
        }
        cases.put("ended share consent", inserted("trainer_share_consents", "consent_id, link_id, member_id, trainer_id,"
            + " member_epoch, trainer_epoch, sensitive_epoch, notice_version, granted_at, ended_at", "RANDOM_UUID(), ?, ?, ?,"
            + " 0, 0, 1, 'v', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP", link, tenth, coach.id));
        cases.put("metric grant", inserted("trainer_coach_metric_grants", "link_id, revision, body_trend, nutrition_targets,"
            + " notice_version, sensitive_epoch, granted_at, expires_at", "?, 'r', 1, 0, 'v', 1, '2026-12-01 00:00:00',"
            + " '2027-01-01 00:00:00'", link));
        cases.put("challenge consent", inserted("trainer_challenge_consent_events", "event_id, user_id, link_id,"
            + " consent_item, consent_action, notice_version, occurred_at",
            "RANDOM_UUID(), ?, ?, 'JOIN', 'GRANTED', 'v', CURRENT_TIMESTAMP", tenth, link));
        cases.put("weight analytics consent", inserted("weight_analytics_consents", "user_id, enabled, access_epoch,"
            + " changed_at", "?, 0, 0, CURRENT_TIMESTAMP", second));
        cases.put("weight permission", inserted("weight_trainer_permissions", "member_id, permission_id, trainer_id,"
            + " link_id, share_consent_id, granted_at", "?, RANDOM_UUID(), ?, ?, RANDOM_UUID(), CURRENT_TIMESTAMP",
            tenth, coach.id, link));
        cases.put("shared equipment", inserted("weight_equipment", "equipment_id, user_id, gym_name, machine_alias,"
            + " exercise_id, unit_kg, weights_kg, shared_with_trainer, created_at, updated_at", "RANDOM_UUID(), ?, 'gym',"
            + " 'machine', '47', 2.5, '', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP", tenth));
        cases.put("social login", inserted("social_accounts", "id, user_id, provider, provider_id",
            "RANDOM_UUID(), ?, 'google', RANDOM_UUID()", tenth));
        cases.put("trainer's social login", inserted("social_accounts", "id, user_id, provider, provider_id",
            "RANDOM_UUID(), ?, 'google', RANDOM_UUID()", coach.id));
        for (String[] pair : new String[][] {{coach.id, member.id}, {trainer.id, second}}) {
            String real = pair[0].equals(coach.id) ? "member" : "trainer";
            cases.put("closed link to a real " + real, inserted("trainer_links", "link_id, trainer_id, member_id,"
                + " trainer_epoch, member_epoch, active_marker, created_at, revoked_at", "RANDOM_UUID(), ?, ?, 0, 0, NULL,"
                + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP", pair));
            cases.put("application to a real " + real, inserted("trainer_memberships", "application_id, trainer_id,"
                + " member_id, trainer_epoch, member_epoch, status, open_marker, code_hash, created_at",
                "RANDOM_UUID(), ?, ?, 0, 0, 'CANCELED', NULL, RANDOM_UUID(), CURRENT_TIMESTAMP", pair));
            cases.put("invite to a real " + real, inserted("trainer_invites", "invite_id, trainer_id, member_id,"
                + " routine_final_id, trainer_epoch, code_hash, created_at, expires_at",
                "RANDOM_UUID(), ?, ?, '" + routine + "', 0, RANDOM_UUID(), CURRENT_TIMESTAMP, CURRENT_TIMESTAMP", pair));
        }
        for (String change : List.of("body_weight_kg = 70", "body_fat_pct = 20",
            "body_composition_snapshot = '[{\"measuredAt\":\"2026-06-01\"}]'", "status = 'SUSPENDED'",
            "is_deleted = 1, deleted_at = CURRENT_TIMESTAMP", "access_epoch = access_epoch + 1")) {
            cases.put(change, updated("user_profiles", change, "user_id = ?", tenth));
        }
        cases.put("suspended trainer", updated("user_profiles", "status = 'SUSPENDED'", "user_id = ?", coach.id));
        cases.put("disconnected", updated("trainer_links", "active_marker = NULL, revoked_at = CURRENT_TIMESTAMP",
            "link_id = ?", link));
        cases.put("not approved", updated("trainer_memberships", "status = 'RELEASED', open_marker = NULL",
            "link_id = ?", link));
        cases.put("service consent withdrawn", updated("trainer_privacy_consents", "granted = 0",
            "user_id = ? AND purpose = 'SERVICE'", tenth));

        var untouched = allRows();
        for (var entry : cases.entrySet()) {
            Runnable undo = entry.getValue().apply();
            var before = allRows();
            assertThat(before).as(entry.getKey()).isNotEqualTo(untouched);
            var answer = owner.call(post(SEED)).andReturn().getResponse();
            assertThat(answer.getStatus() + " " + answer.getContentAsString()).as(entry.getKey())
                .startsWith("409 ").contains(CONFLICT);
            assertThat(allRows()).as(entry.getKey()).isEqualTo(before);
            undo.run();
            assertThat(allRows()).as("undo " + entry.getKey()).isEqualTo(untouched);
        }
        owner.call(post(SEED)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CREATED"));
    }

    /** The marker is the last write, so refusing it shows that the consents and fixtures before it are undone as well. */
    @Test
    void aFailureAtTheVeryEndLeavesNothingBehind() throws Exception {
        expandedAccounts();
        var before = allRows();
        jdbc.execute("ALTER TABLE " + MARKER + " ADD CONSTRAINT refuse_for_test CHECK (trainer_id <> '" + coach.id + "')");
        try {
            owner.call(post(SEED)).andExpect(status().isInternalServerError());
            assertThat(allRows()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE " + MARKER + " DROP CONSTRAINT refuse_for_test");
        }
        owner.call(post(SEED)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CREATED"));
    }

    @Test
    void aCollisionChangesNothingAndCanBeRetried() throws Exception {
        expandedAccounts();
        var before = allRows();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var answer = transaction.execute(status -> {
                jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", owner.id);
                try {
                    return pool.submit(() -> owner.call(post(SEED)).andReturn().getResponse()).get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(answer.getStatus()).isEqualTo(409);
            assertThat(answer.getContentAsString()).contains("SANDBOX_BUSY");
        }
        assertThat(allRows()).isEqualTo(before);
        owner.call(post(SEED)).andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- forgetting

    @Test
    void resetForgetsOnlyThisSandboxsMarker() throws Exception {
        for (String trainerId : List.of(coach.id, trainer.id)) {
            mark(trainerId);
        }
        reset().andExpect(status().isOk());
        assertThat(marked(coach.id)).isFalse();
        assertThat(marked(trainer.id)).isTrue();
    }

    @Test
    void purgingTheWithdrawnTrainerRemovesTheMarker() {
        mark(coach.id);
        LocalDateTime cutoff = LocalDateTime.of(2001, 2, 1, 0, 0);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?", cutoff.minusDays(1), coach.id);
        readCommitted(() -> assertThat(purger.purgeUser(coach.id, cutoff)).containsEntry("user_profiles", 1));
        assertThat(marked(coach.id)).isFalse();
    }

    // ---------------------------------------------------------------- helpers

    /** H2 itself fails with a NullPointerException when a cascading delete runs at REPEATABLE_READ. */
    private void readCommitted(Runnable deletes) {
        var separately = new TransactionTemplate(transaction.getTransactionManager());
        separately.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        separately.executeWithoutResult(status -> deletes.run());
    }

    private void refused(String code) throws Exception {
        owner.call(post(SEED)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
    }

    private Object answer(String outcome, LocalDate baseDate) {
        return json.createObjectNode().put("status", outcome).put("members", 10).put("baseDate", baseDate.toString())
            .put("version", "coach-1");
    }

    private void mark(String trainerId) {
        jdbc.update("INSERT INTO " + MARKER + " (trainer_id, fixture_version, base_date, created_at)"
            + " VALUES (?, 'coach-1', CURRENT_DATE, CURRENT_TIMESTAMP)", trainerId);
        assertThat(marked(trainerId)).isTrue();
    }

    private boolean marked(String trainerId) {
        return !jdbc.queryForList("SELECT trainer_id FROM " + MARKER + " WHERE trainer_id = ?", trainerId).isEmpty();
    }

    private static List<String> members(Map<String, String> ids, int from, int to) {
        return IntStream.rangeClosed(from, to).mapToObj(number -> ids.get("MEMBER_" + number)).toList();
    }

    /** One change to the database. Applying it returns how to take exactly that change back. */
    private interface Case {
        Runnable apply();
    }

    private Case inserted(String table, String columns, String values, String... args) {
        return () -> {
            List<Map<String, Object>> before = jdbc.queryForList("SELECT * FROM " + table);
            assertThat(jdbc.update("INSERT INTO " + table + " (" + columns + ") VALUES (" + values + ")",
                (Object[]) args)).isOne();
            var added = new ArrayList<>(jdbc.queryForList("SELECT * FROM " + table));
            added.removeAll(before);
            assertThat(added).hasSize(1);
            var key = jdbc.queryForList("SELECT column_name FROM information_schema.key_column_usage k"
                + " JOIN information_schema.table_constraints c USING (constraint_schema, constraint_name)"
                + " WHERE c.constraint_type = 'PRIMARY KEY' AND LOWER(c.table_name) = ?", String.class, table);
            return () -> assertThat(jdbc.update("DELETE FROM " + table + " WHERE "
                    + String.join(" AND ", key.stream().map(column -> column + " = ?").toList()),
                key.stream().map(added.getFirst()::get).toArray())).isOne();
        };
    }

    private Case updated(String table, String change, String where, String id) {
        return () -> {
            Map<String, Object> before = jdbc.queryForMap("SELECT * FROM " + table + " WHERE " + where, id);
            assertThat(jdbc.update("UPDATE " + table + " SET " + change + " WHERE " + where, id)).isOne();
            List<String> columns = Arrays.stream(change.split(", ")).map(part -> part.split(" = ")[0]).toList();
            List<Object> values = new ArrayList<>(columns.stream().map(before::get).toList());
            values.add(id);
            return () -> assertThat(jdbc.update("UPDATE " + table + " SET " + String.join(" = ?, ", columns)
                + " = ? WHERE " + where, values.toArray())).isOne();
        };
    }

    private Map<String, String> expandedAccounts() {
        Map<String, String> ids = new LinkedHashMap<>();
        jdbc.query("SELECT sandbox_persona, user_id FROM user_profiles WHERE sandbox_owner_id = ?",
            rs -> {
                ids.put(rs.getString(1), rs.getString(2));
            }, owner.id);
        assertThat(ids).hasSize(11);
        return ids;
    }
}
