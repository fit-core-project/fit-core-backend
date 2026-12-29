package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.membership.SandboxMemberships;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxFilter;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A used sandbox of the release with two members, taken through V36 and POST /api/v1/admin/sandbox to ten members.
 *
 * <p>The application starts on the V35 schema and the test applies V36 itself. That happens once for each database, so
 * this class holds one journey. V38 columns and V50 credit tables support current calls on the legacy schema.
 */
@Sql("/db/migration/V38__trainer_relationships.sql")
@TestPropertySource(properties = {"spring.flyway.target=35", "fit.trainer.pt.enabled=true",
    "fit.trainer.pt.sessions.enabled=true"})
class OwnerSandboxUpgradeTest extends SandboxPaidSupport {
    private static final String SHARES = "/api/trainer/shares";

    @Autowired TransactionTemplate transaction;
    @Autowired PrivacyConsentService consents;
    @Autowired SandboxMemberships memberships;
    @Autowired DataSource database;

    private String routine;
    private String workout;
    private String diet;
    private String share;

    /** What the earlier release did on its first POST. The current one cannot do it on the V35 schema. */
    @Override
    @BeforeEach
    void createSandbox() {
        var credits = new ResourceDatabasePopulator(new ClassPathResource("db/migration/V50__trainer_credits.sql"));
        credits.setSqlScriptEncoding("UTF-8");
        credits.execute(database);
        transaction.executeWithoutResult(status -> {
            String trainerId = addOriginal(SandboxPersona.TRAINER);
            List<String> memberIds = List.of(addOriginal(SandboxPersona.MEMBER_1), addOriginal(SandboxPersona.MEMBER_2));
            memberIds.forEach(id -> consents.grant(id, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version()));
            memberships.connect(owner.id, trainerId, memberIds);
        });
        readOriginalAccounts();
    }

    private String addOriginal(SandboxPersona key) {
        var account = UserProfileEntity.builder()
            .email("sandbox+" + UUID.randomUUID() + "@sandbox.fitcore.invalid").build();
        account.restoreSandboxProfile(key.getNickname());
        String id = users.saveAndFlush(account).getUserId();
        assertThat(jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ?, account_role = ?"
            + " WHERE user_id = ?", owner.id, key.name(), key.getRole().name(), id)).isOne();
        return id;
    }

    private void readOriginalAccounts() {
        coach = new Persona(SandboxPersona.TRAINER);
        first = new Persona(SandboxPersona.MEMBER_1);
        second = new Persona(SandboxPersona.MEMBER_2);
        members = List.of(first, second);
    }

    @Test
    void aUsedSandboxOfThreeGrowsToElevenAndLosesNothing() throws Exception {
        String realLink = connect(trainer, member);
        logDiet(owner, "owner-meal");
        logDiet(member, "real-meal");
        useTheOriginalAccounts();
        List<String> original = personaIds();
        String coachToken = personaToken(SandboxPersona.TRAINER);
        String firstToken = personaToken(SandboxPersona.MEMBER_1);
        String firstLink = onlyLink(first);

        // The migration alone changes no row and creates no account.
        var before = allRows();
        var applied = Flyway.configure().dataSource(database).locations("classpath:db/migration").target("36").load()
            .migrate();
        assertThat(applied.migrations).extracting(migration -> migration.version).containsExactly("36");
        assertThat(added(before, allRows())).containsOnlyKeys("flyway_schema_history");

        // Reading reports what is there and never upgrades. The original accounts stay usable, the new keys do not exist.
        before = allRows();
        JsonNode waiting = body(owner.call(get(SANDBOX)).andExpect(status().isOk()));
        assertThat(waiting.required("ready").asBoolean()).isFalse();
        assertThat(keys(waiting)).containsExactly("TRAINER", "MEMBER_1", "MEMBER_2");
        first.call(get(PROFILE)).andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value("edited-first"));
        for (String key : List.of("MEMBER_3", "MEMBER_10")) {
            withHeader(owner, key, get(PROFILE)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
            enter(owner, key).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
        }
        reset().andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
        for (Actor other : List.of(member, trainer)) {
            other.call(post(SANDBOX)).andExpect(status().isForbidden());
        }
        assertThat(allRows()).isEqualTo(before);

        // The upgrade.
        JsonNode upgraded = body(owner.call(post(SANDBOX)).andExpect(status().isOk()));
        assertThat(upgraded.required("ready").asBoolean()).isTrue();
        assertThat(keys(upgraded)).containsExactly("TRAINER", "MEMBER_1", "MEMBER_2", "MEMBER_3", "MEMBER_4", "MEMBER_5",
            "MEMBER_6", "MEMBER_7", "MEMBER_8", "MEMBER_9", "MEMBER_10");
        assertThat(upgraded.required("personas").required(1).required("nickname").asText()).isEqualTo("edited-first");
        readOriginalAccounts();
        assertThat(personaIds()).as("The same synthetic accounts").isEqualTo(original);
        List<Persona> newcomers = new ArrayList<>();
        for (int number = 3; number <= 10; number++) {
            newcomers.add(new Persona(SandboxPersona.valueOf("MEMBER_" + number)));
        }

        // Every earlier row of every table is still there, unchanged. Each new one belongs to one of the eight.
        var added = added(before, allRows());
        assertThat(added).containsOnlyKeys("user_profiles", "trainer_links", "trainer_memberships",
            "trainer_privacy_consents", "trainer_privacy_consent_audit");
        added.forEach((table, rows) -> {
            assertThat(rows).as(table).hasSize(8);
            assertThat(rows).as(table).allMatch(row -> newcomers.stream().anyMatch(persona -> row.contains(persona.id)));
        });

        // Tokens from before the upgrade go on, and each new account can be entered.
        withToken(coachToken, get(PROFILE)).andExpect(status().isOk())
            .andExpect(header().string(SandboxFilter.HEADER, "TRAINER"));
        withToken(firstToken, get(PROFILE)).andExpect(status().isOk())
            .andExpect(jsonPath("$.nickname").value("edited-first"));
        for (Persona persona : newcomers) {
            enter(owner, persona.key.name()).andExpect(status().isOk()).andExpect(jsonPath("$.userId").value(persona.id));
            withToken(personaToken(persona.key), get(ME)).andExpect(status().isOk())
                .andExpect(header().string(SandboxFilter.HEADER, persona.key.name()))
                .andExpect(jsonPath("$.role").value("MEMBER")).andExpect(jsonPath("$.owner").value(false));
        }

        // Usage goes on where it was, and each new account starts with counts of its own.
        expectUsage(first, "SANDBOX_MEMBER", "DIET", 10, 3, 10);
        expectUsage(coach, "SANDBOX_TRAINER", "DIET", 10, 1, 10);
        expectUsage(second, "SANDBOX_MEMBER", "DIET", 10, 0, 10);
        expectUsage(owner, "MASTER", "DIET", 10, 0, 10);
        for (Persona persona : newcomers) {
            expectUsage(persona, "SANDBOX_MEMBER", "DIET", 10, 0, 10);
        }

        // Connections: the shared one is the same, the ended one stays ended, and the capacity is still ten.
        assertThat(onlyLink(first)).isEqualTo(firstLink);
        coach.call(get(SHARES + "/received/" + firstLink + "/" + share)).andExpect(status().isOk());
        second.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
        for (Persona persona : newcomers) {
            persona.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].linkId").value(onlyLink(persona)));
        }
        coach.call(get(MEMBERS + "/capacity")).andExpect(jsonPath("$.maxMembers").value(10))
            .andExpect(jsonPath("$.activeCount").value(9)).andExpect(jsonPath("$.remaining").value(1));
        member.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].linkId").value(realLink));

        expectNothingIsExposed(newcomers);

        // Repeating it changes nothing at all.
        before = allRows();
        for (int repeat = 0; repeat < 2; repeat++) {
            assertThat(body(owner.call(post(SANDBOX)).andExpect(status().isOk()))).isEqualTo(upgraded);
        }
        assertThat(allRows()).isEqualTo(before);

        // The member who left can come back, which fills the last place. A reset then keeps the accounts and the usage.
        connect(coach, second);
        coach.call(get(MEMBERS + "/capacity")).andExpect(jsonPath("$.remaining").value(0));
        var money = financialRows();
        reset().andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));
        assertThat(financialRows()).isEqualTo(money);
        readOriginalAccounts();
        assertThat(personaIds()).isEqualTo(original);
        coach.call(get(LINKS)).andExpect(jsonPath("$.length()").value(10));
        first.call(get("/api/routines/finals")).andExpect(jsonPath("$.content").isEmpty());
        member.call(get(LINKS)).andExpect(jsonPath("$[0].linkId").value(realLink));
    }

    /** A new account sees nothing of an old one, the owner or a real person, and none of them sees anything of it. */
    private void expectNothingIsExposed(List<Persona> newcomers) throws Exception {
        String firstLink = onlyLink(first);
        List<Actor> strangers = new ArrayList<>(List.of(owner, member, trainer, second));
        strangers.addAll(newcomers);
        for (Actor stranger : strangers) {
            stranger.call(get(FINAL, routine)).andExpect(status().is4xxClientError());
            stranger.call(get(WORKOUT, workout)).andExpect(status().is4xxClientError());
            stranger.call(delete(DIET_LOGS + "/" + diet)).andExpect(status().is4xxClientError());
            stranger.call(get(SHARES + "/received/" + firstLink)).andExpect(status().is4xxClientError());
            stranger.call(get("/api/trainer/pt/links/" + firstLink + "/sessions/summary"))
                .andExpect(status().is4xxClientError());
        }
        for (Persona persona : newcomers) {
            persona.call(get(PROFILE)).andExpect(jsonPath("$.nickname").value(persona.key.getNickname()));
            persona.call(get("/api/routines/finals")).andExpect(jsonPath("$.content").isEmpty());
            coach.call(get(SHARES + "/received/" + onlyLink(persona))).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        }
        String own = logDiet(newcomers.getLast(), "newcomer-meal");
        for (Actor stranger : List.of(owner, member, coach, first, newcomers.getFirst())) {
            stranger.call(delete(DIET_LOGS + "/" + own)).andExpect(status().is4xxClientError());
        }
        String day = "?date=" + today();
        for (Actor other : List.of(owner, coach, first, second, member, newcomers.getFirst())) {
            other.call(get(DIET_LOGS + day)).andExpect(result -> assertThat(result.getResponse().getContentAsString())
                .doesNotContain("newcomer-meal"));
        }
    }

    /** Records, sharing, lessons, a code, paid calls and one ended connection, all through the same screens as a user. */
    private void useTheOriginalAccounts() throws Exception {
        first.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON)
            .content("{\"nickname\":\"edited-first\",\"notes\":\"kept\"}")).andExpect(status().isOk());
        diet = logDiet(first, "kept-meal");
        first.call(put("/api/nutrition-targets/me").contentType(MediaType.APPLICATION_JSON)
            .content("{\"kcalGoal\":2000}")).andExpect(status().is2xxSuccessful());
        routine = saveRoutine(first);
        workout = finishWorkout(first, playerPayload(first, routine));

        String link = onlyLink(first);
        share = shareWorkout(link);
        String coaching = "/api/trainer/coaching/links/" + link + "/shares/" + share + "/comments";
        coach.call(submit(coaching, json.createObjectNode().put("requestId", UUID.randomUUID().toString())
            .put("body", "kept comment"))).andExpect(status().is2xxSuccessful());
        String pt = "/api/trainer/pt/links/" + link;
        coach.call(submit(pt + "/appointments", json.createObjectNode().put("date", today().plusDays(7).toString())
            .put("startTime", "10:00").put("endTime", "11:00"))).andExpect(status().isCreated());
        coach.call(submit(pt + "/sessions/grants", json.createObjectNode().put("version", 0)
            .put("requestId", UUID.randomUUID().toString()).put("quantity", 10))).andExpect(status().is2xxSuccessful());

        coach.call(delete(LINKS + "/{id}", onlyLink(second))).andExpect(status().isNoContent());
        coach.call(post(MEMBERS + "/code")).andExpect(status().is2xxSuccessful());
        for (Actor caller : List.of(first, first, first, coach)) {
            askAi(caller).andExpect(status().isOk());
        }
    }

    private String shareWorkout(String link) throws Exception {
        first.call(put("/api/trainer/privacy/consents/SENSITIVE").contentType(MediaType.APPLICATION_JSON)
            .content(json.createObjectNode().put("version", ConsentPurpose.SENSITIVE.version()).put("confirmed", true)
                .toString())).andExpect(status().isOk());
        String consent = SHARES + "/links/" + link + "/consent";
        JsonNode notice = body(first.call(get(consent)).andExpect(status().isOk()));
        first.call(put(consent).contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
            .put("confirmed", true).set("noticeVersion", notice.required("noticeVersion")).toString()))
            .andExpect(status().isOk());
        var item = json.createObjectNode().put("linkId", link).put("itemType", "WORKOUT").put("itemId", workout);
        JsonNode preview = body(first.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        item.put("confirmed", true);
        item.set("noticeVersion", preview.required("noticeVersion"));
        item.set("previewHash", preview.required("previewHash"));
        return body(first.call(submit(SHARES, item)).andExpect(status().isOk())).required("shareId").asText();
    }

    private String logDiet(Actor actor, String food) throws Exception {
        actor.call(post(DIET_LOGS).contentType(MediaType.APPLICATION_JSON).content(json.createArrayNode()
            .add(json.createObjectNode().put("logDate", today().toString()).put("foodName", food).put("kcal", 100)
                .put("source", "manual")).toString())).andExpect(status().isCreated());
        return jdbc.queryForObject("SELECT id FROM diet_logs WHERE user_id = ? AND food_name = ?", String.class,
            actor.id, food);
    }

    private static List<String> keys(JsonNode state) {
        return state.required("personas").valueStream().map(persona -> persona.required("key").asText()).toList();
    }

    /** The rows that are new, by table. Fails when an earlier row is gone or no longer exactly the same. */
    private static Map<String, List<String>> added(Map<String, List<String>> before, Map<String, List<String>> after) {
        assertThat(after.keySet()).isEqualTo(before.keySet());
        Map<String, List<String>> added = new TreeMap<>();
        after.forEach((table, rows) -> {
            List<String> rest = new ArrayList<>(rows);
            for (String row : before.get(table)) {
                assertThat(rest.remove(row)).as("%s still has %s", table, row).isTrue();
            }
            if (!rest.isEmpty()) {
                added.put(table.toLowerCase(), rest);
            }
        });
        return added;
    }
}
