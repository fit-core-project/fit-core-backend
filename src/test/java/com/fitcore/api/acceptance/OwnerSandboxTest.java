package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.global.auth.SandboxFilter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The owner sandbox through the real filter chain, signed logins and committed H2 rows. */
@TestPropertySource(properties = {
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true", "fit.trainer.analytics-enabled=true",
    // MariaDB's default. It exposes a check that re-reads a stale snapshot after waiting for a lock.
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
class OwnerSandboxTest extends SandboxJourneySupport {
    private static final String CONFIRMED = "{\"confirmed\":true}";
    /** The members that a sandbox of an earlier release does not have. */
    private static final Set<SandboxPersona> LATER =
        EnumSet.range(SandboxPersona.MEMBER_3, SandboxPersona.MEMBER_10);

    @Autowired TransactionTemplate transaction;

    // ---------------------------------------------------------------- who may use it

    @Test
    void nobodyButTheVerifiedOwnerCanSeeCreateResetOrEnterASandbox() throws Exception {
        owner.call(submit("/api/admin/accounts/" + otherMember.id + "/role",
            json.createObjectNode().put("role", "ADMIN"))).andExpect(status().isNoContent());
        var login = socialAccounts.findByUserUserId(otherMember.id).getFirst();
        Actor delegate = new Actor(users.findById(otherMember.id).orElseThrow(), login.getId());
        delegate.call(get("/api/admin/audit-logs")).andExpect(status().isOk());
        // An older owner token does not say which login it came from, so it carries no owner authority either.
        Actor unnamedOwnerLogin = new Actor(users.findById(owner.id).orElseThrow(), null);
        unnamedOwnerLogin.call(get(PROFILE)).andExpect(status().isOk());

        var before = allRows();
        for (Actor other : List.of(member, trainer, delegate, unnamedOwnerLogin)) {
            for (MockHttpServletRequestBuilder control : controls()) {
                other.call(control).andExpect(status().isForbidden());
            }
            for (SandboxPersona key : SandboxPersona.values()) {
                withHeader(other, key.name(), get(PROFILE)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"))
                    .andExpect(header().doesNotExist(SandboxFilter.HEADER));
                // The answer must not depend on the value, the path or whether a sandbox exists.
                withHeader(other, key.name(), get("/api/admin/audit-logs")).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
            }
            withHeader(other, "", put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(nickname("bypass")))
                .andExpect(status().isForbidden());
        }
        for (MockHttpServletRequestBuilder control : controls()) {
            mvc.perform(control).andExpect(status().isUnauthorized());
        }
        mvc.perform(get(PROFILE).header(SandboxFilter.HEADER, "MEMBER_1")).andExpect(status().isUnauthorized());
        assertThat(allRows()).isEqualTo(before);
    }

    @Test
    void ownerAuthorityIsCheckedAgainOnEveryRequest() throws Exception {
        first.call(get(PROFILE)).andExpect(status().isOk());
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", "moved-" + UUID.randomUUID(), owner.id);
        first.call(get(PROFILE)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("SANDBOX_OWNER_ONLY"));
        reset().andExpect(status().isForbidden());

        // The next owner starts empty and never inherits the previous sandbox.
        Actor next = registerOperator();
        next.call(get(SANDBOX)).andExpect(jsonPath("$.ready").value(false)).andExpect(jsonPath("$.personas").isEmpty());
        withHeader(next, "MEMBER_1", get(PROFILE)).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
        next.call(post(SANDBOX + "/reset").contentType(MediaType.APPLICATION_JSON).content(CONFIRMED))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
    }

    @Test
    void theSyntheticAccountsHaveNoUsableLoginOfTheirOwn() throws Exception {
        for (Persona persona : personas()) {
            persona.callWithOwnToken(get(PROFILE)).andExpect(status().isUnauthorized());
            persona.callWithOwnToken(get(SANDBOX)).andExpect(status().isUnauthorized());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM social_accounts s JOIN user_profiles u"
            + " ON u.user_id = s.user_id WHERE u.sandbox_owner_id = ?", Integer.class, owner.id)).isZero();
    }

    // ---------------------------------------------------------------- creating

    @Test
    void creatingMakesOneTrainerAndTenConnectedMembersExactlyOnce() throws Exception {
        var before = allRows();
        var created = owner.call(post(SANDBOX)).andExpect(status().isOk());
        var read = owner.call(get(SANDBOX)).andExpect(status().isOk());
        for (var answer : List.of(created, read)) {
            assertThat(body(answer)).isEqualTo(json.readTree("""
                {"ready":true,"personas":[
                  {"key":"TRAINER","role":"TRAINER","nickname":"샌드박스 트레이너"},
                  {"key":"MEMBER_1","role":"MEMBER","nickname":"샌드박스 회원 1"},
                  {"key":"MEMBER_2","role":"MEMBER","nickname":"샌드박스 회원 2"},
                  {"key":"MEMBER_3","role":"MEMBER","nickname":"샌드박스 회원 3"},
                  {"key":"MEMBER_4","role":"MEMBER","nickname":"샌드박스 회원 4"},
                  {"key":"MEMBER_5","role":"MEMBER","nickname":"샌드박스 회원 5"},
                  {"key":"MEMBER_6","role":"MEMBER","nickname":"샌드박스 회원 6"},
                  {"key":"MEMBER_7","role":"MEMBER","nickname":"샌드박스 회원 7"},
                  {"key":"MEMBER_8","role":"MEMBER","nickname":"샌드박스 회원 8"},
                  {"key":"MEMBER_9","role":"MEMBER","nickname":"샌드박스 회원 9"},
                  {"key":"MEMBER_10","role":"MEMBER","nickname":"샌드박스 회원 10"}]}
                """));
        }
        assertThat(allRows()).as("Creating again changes nothing").isEqualTo(before);

        for (String id : personaIds()) {
            var account = users.findById(id).orElseThrow();
            assertThat(account.getEmail()).endsWith("@sandbox.fitcore.invalid");
            assertThat(account.getName()).isNull();
            assertThat(account.getBirthDate()).isNull();
            assertThat(account.getBodyWeightKg()).isNull();
        }
        expectConnected();
    }

    @Test
    void simultaneousFirstCreationsStillMakeOneSandbox() throws Exception {
        Actor next = registerOperator();
        var barrier = new CyclicBarrier(4);
        Callable<Integer> create = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return next.call(post(SANDBOX)).andReturn().getResponse().getStatus();
        };
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (var answer : pool.invokeAll(List.of(create, create, create, create), 30, TimeUnit.SECONDS)) {
                assertThat(answer.get()).isEqualTo(200);
            }
        }
        assertThat(jdbc.queryForList("SELECT sandbox_persona FROM user_profiles WHERE sandbox_owner_id = ?",
            String.class, next.id)).containsExactlyInAnyOrder("TRAINER", "MEMBER_1", "MEMBER_2", "MEMBER_3", "MEMBER_4",
            "MEMBER_5", "MEMBER_6", "MEMBER_7", "MEMBER_8", "MEMBER_9", "MEMBER_10");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links l JOIN user_profiles u"
            + " ON u.user_id = l.trainer_id WHERE u.sandbox_owner_id = ?", Integer.class, next.id)).isEqualTo(10);
    }

    // ---------------------------------------------------------------- the three accounts of an earlier release

    @Test
    void simultaneousUpgradesAddTheMissingMembersOnce() throws Exception {
        removePersonas(LATER);
        List<String> original = List.of(coach.id, first.id, second.id);
        var barrier = new CyclicBarrier(4);
        Callable<Integer> create = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return owner.call(post(SANDBOX)).andReturn().getResponse().getStatus();
        };
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (var answer : pool.invokeAll(List.of(create, create, create, create), 30, TimeUnit.SECONDS)) {
                assertThat(answer.get()).isEqualTo(200);
            }
        }
        createSandbox(); // reads the accounts again
        assertThat(List.of(coach.id, first.id, second.id)).isEqualTo(original);
        assertThat(Set.copyOf(personaIds())).hasSize(11);
        expectConnected();
    }

    /** An upgrade waits for work already running in an old account, and gives up without leaving half a sandbox. */
    @Test
    void anUpgradeThatCollidesChangesNothingAndCanBeRetried() throws Exception {
        removePersonas(LATER);
        var before = allRows();
        for (String busy : List.of(owner.id, coach.id, first.id)) {
            try (var pool = Executors.newSingleThreadExecutor()) {
                var answer = transaction.execute(status -> {
                    jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", busy);
                    try {
                        return pool.submit(() -> owner.call(post(SANDBOX)).andReturn().getResponse())
                            .get(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
                assertThat(answer.getStatus()).isEqualTo(409);
                assertThat(answer.getContentAsString()).contains("SANDBOX_BUSY");
            }
            assertThat(allRows()).isEqualTo(before);
        }
        createSandbox();
        expectConnected();
    }

    /** Which accounts are the right ones is not knowable here, so nothing is added, repaired or removed. */
    @ParameterizedTest
    @ValueSource(strings = {"TRAINER", "MEMBER_1", "MEMBER_10", "MEMBER_1,MEMBER_2", "TRAINER,MEMBER_2",
        "MEMBER_4,MEMBER_5,MEMBER_6,MEMBER_7,MEMBER_8,MEMBER_9,MEMBER_10",
        "MEMBER_2,MEMBER_3,MEMBER_4,MEMBER_5,MEMBER_6,MEMBER_7,MEMBER_8,MEMBER_9,MEMBER_10",
        "MEMBER_1,MEMBER_2,MEMBER_3,MEMBER_4,MEMBER_5,MEMBER_6,MEMBER_7,MEMBER_8,MEMBER_9,MEMBER_10"})
    void anyOtherIncompleteSandboxIsRefusedAndLeftAsItIs(String missing) throws Exception {
        List<SandboxPersona> gone = Arrays.stream(missing.split(",")).map(SandboxPersona::valueOf).toList();
        removePersonas(gone);
        expectRefusedUpgrade(11 - gone.size());
    }

    /** Three accounts are not enough: each must be open, and the trainer must still have its first capacity. */
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE user_profiles SET status = 'BANNED' WHERE sandbox_owner_id = ? AND sandbox_persona = 'TRAINER'",
        "UPDATE user_profiles SET status = 'BANNED' WHERE sandbox_owner_id = ? AND sandbox_persona = 'MEMBER_2'",
        "UPDATE user_profiles SET status = NULL WHERE sandbox_owner_id = ? AND sandbox_persona = 'MEMBER_1'",
        "UPDATE trainer_member_capacities SET max_members = 9 WHERE trainer_id ="
            + " (SELECT user_id FROM user_profiles WHERE sandbox_owner_id = ? AND sandbox_persona = 'TRAINER')",
        "DELETE FROM trainer_member_capacities WHERE trainer_id ="
            + " (SELECT user_id FROM user_profiles WHERE sandbox_owner_id = ? AND sandbox_persona = 'TRAINER')"})
    void aDamagedOriginalSandboxIsRefusedAndLeftAsItIs(String damage) throws Exception {
        removePersonas(LATER);
        assertThat(jdbc.update(damage, owner.id)).isOne();
        expectRefusedUpgrade(3);
    }

    /** A withdrawn account does not show, but it still holds its key. */
    @Test
    void aSandboxWithWithdrawnAccountsIsRefusedToo() throws Exception {
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE sandbox_owner_id = ? AND sandbox_persona = 'MEMBER_7'",
            owner.id);
        expectRefusedUpgrade(10);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE sandbox_owner_id = ? AND sandbox_persona"
            + " NOT IN ('TRAINER', 'MEMBER_1', 'MEMBER_2')", owner.id);
        expectRefusedUpgrade(3);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE sandbox_owner_id = ?", owner.id);
        expectRefusedUpgrade(0);
    }

    private void expectRefusedUpgrade(int shown) throws Exception {
        var before = allRows();
        owner.call(get(SANDBOX)).andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(false))
            .andExpect(jsonPath("$.personas.length()").value(shown));
        owner.call(post(SANDBOX)).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("SANDBOX_INCOMPLETE"));
        reset().andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
        assertThat(allRows()).isEqualTo(before);
    }

    // ---------------------------------------------------------------- switching and leaving

    @Test
    void eachRequestActsAsTheChosenPersonaAndLeavingIsJustOmittingTheHeader() throws Exception {
        String ownersDiet = logDiet(owner, "owner-meal");
        String ownersRoutine = saveRoutine(owner);
        var ownerBefore = body(owner.call(get(PROFILE)));

        for (Persona persona : Stream.concat(personas().stream(), Stream.of(first)).toList()) {
            persona.call(get(ME)).andExpect(status().isOk())
                .andExpect(header().string(SandboxFilter.HEADER, persona.key.name()))
                .andExpect(jsonPath("$.role").value(persona.key.getRole().name()))
                .andExpect(jsonPath("$.owner").value(false));
            owner.call(get(ME)).andExpect(status().isOk()).andExpect(header().doesNotExist(SandboxFilter.HEADER))
                .andExpect(jsonPath("$.role").value("ADMIN")).andExpect(jsonPath("$.owner").value(true));
        }

        first.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(nickname("changed-in-sandbox")))
            .andExpect(status().isOk());
        String diet = logDiet(first, "sandbox-meal");
        String routine = saveRoutine(first);
        String workout = finishWorkout(first, playerPayload(first, routine));

        // Nothing written inside reaches the owner, the other personas or a real member, and the reverse.
        List<Actor> outsiders = new ArrayList<>(List.of(owner, coach, member));
        outsiders.addAll(members.subList(1, members.size()));
        for (Actor outsider : outsiders) {
            outsider.call(get(FINAL, routine)).andExpect(status().is4xxClientError());
            outsider.call(get(WORKOUT, workout)).andExpect(status().is4xxClientError());
            outsider.call(delete(DIET_LOGS + "/" + diet)).andExpect(status().is4xxClientError());
        }
        for (Persona persona : personas()) {
            persona.call(get(FINAL, ownersRoutine)).andExpect(status().is4xxClientError());
            persona.call(delete(DIET_LOGS + "/" + ownersDiet)).andExpect(status().is4xxClientError());
        }
        assertThat(body(owner.call(get(PROFILE)))).isEqualTo(ownerBefore);
        assertThat(jdbc.queryForObject("SELECT user_id FROM diet_logs WHERE food_name = 'sandbox-meal' AND id = ?",
            String.class, diet)).isEqualTo(first.id);
    }

    @Test
    void aHeaderThatIsNotExactlyOneKeyIsRefusedAndNeverActsAsTheOwner() throws Exception {
        var before = allRows();
        for (String value : List.of("", " ", "trainer", "Member_1", " TRAINER", "TRAINER ", "TRAINER,MEMBER_1", "ADMIN",
            "OWNER", "null", "0", "MEMBER_0", "MEMBER_11", "MEMBER_01", "MEMBER_", "member_10", "MEMBER_1,MEMBER_10",
            member.id, first.id, owner.id)) {
            withHeader(owner, value, put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(nickname("leak")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SANDBOX_HEADER_INVALID"))
                .andExpect(jsonPath("$.status").value(400)).andExpect(header().doesNotExist(SandboxFilter.HEADER));
        }
        owner.call(put(PROFILE).header(SandboxFilter.HEADER, "MEMBER_1", "MEMBER_1")
                .contentType(MediaType.APPLICATION_JSON).content(nickname("leak")))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SANDBOX_HEADER_INVALID"));
        assertThat(allRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({
        "DELETE, /api/profile/me", "GET, /api/admin/audit-logs", "POST, /api/admin/accounts/search",
        "GET, /api/admin/ai-budget", "GET, /api/admin/exercises", "GET, /api/dev/anything",
        "POST, /api/v1/auth/agreements", "GET, /api/v1/auth/social-accounts", "POST, /api/v1/auth/owner-link/open",
        "POST, /api/v1/auth/email/login", "POST, /api/v1/auth/email/signup/complete",
        "POST, /api/v1/auth/email/link/start", "GET, /api/v1/auth/email/link", "DELETE, /api/v1/auth/email/link",
        "GET, /api/v1/admin/other", "POST, /api/trainer-applications/me", "PATCH, /api/profile/me",
        "GET, /api/profile/me/", "GET, /api/some-later-feature", "GET, /swagger-ui.html", "GET, /"
    })
    void everythingOutsideTheListedRoutesIsClosedInsideTheSandbox(String method, String path) throws Exception {
        var before = allRows();
        for (Persona persona : List.of(coach, first)) {
            persona.call(request(HttpMethod.valueOf(method), path)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
        }
        assertThat(allRows()).isEqualTo(before);
        owner.call(get(PROFILE)).andExpect(status().isOk());
    }

    @Test
    void controlsAlwaysRunAsTheOwnerWhateverTheHeaderSays() throws Exception {
        for (String value : List.of("MEMBER_1", "TRAINER", "nonsense")) {
            withHeader(owner, value, get(SANDBOX)).andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true))
                .andExpect(header().doesNotExist(SandboxFilter.HEADER));
        }
    }

    @Test
    void browsersMaySendAndReadTheHeader() throws Exception {
        mvc.perform(options(PROFILE).header(HttpHeaders.ORIGIN, "http://localhost:3000")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,x-fitcore-sandbox"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS,
                org.hamcrest.Matchers.containsStringIgnoringCase(SandboxFilter.HEADER)));
        first.call(get(PROFILE).header(HttpHeaders.ORIGIN, "http://localhost:3000")).andExpect(status().isOk())
            .andExpect(header().stringValues(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS,
                org.hamcrest.Matchers.hasItem(org.hamcrest.Matchers.containsString(SandboxFilter.HEADER))));
    }

    // ---------------------------------------------------------------- isolation

    @Test
    void joinCodesDoNotWorkAcrossTheBoundaryAndLookLikeUnknownCodes() throws Exception {
        agreeToService(member);
        String unknown = answer(member, application("AAAA-BBBB-CCCC-DDDD"));
        String realCode = issueCode(trainer);
        String sandboxCode = issueCode(coach);
        var before = memberships();

        assertThat(answer(first, application(realCode))).isEqualTo(answer(first, application("AAAA-BBBB-CCCC-DDDD")));
        first.call(application(realCode)).andExpect(status().isNotFound());
        assertThat(answer(member, application(sandboxCode))).isEqualTo(unknown);
        member.call(application(sandboxCode)).andExpect(status().isNotFound());

        assertThat(memberships()).isEqualTo(before);
        member.call(application(realCode)).andExpect(status().is2xxSuccessful());
        // Inside, the same code is known. This member is already connected, so the open connection is returned.
        first.call(application(sandboxCode)).andExpect(status().is2xxSuccessful())
            .andExpect(jsonPath("$.linkId").value(onlyLink(first)));
        expectConnected();
    }

    @Test
    void invitesDoNotWorkAcrossTheBoundary() throws Exception {
        JsonNode real = invite(trainer);
        JsonNode synthetic = invite(coach);
        connect(trainer, member);

        first.call(preview(real)).andExpect(status().isNotFound());
        first.call(accept(real)).andExpect(status().isNotFound());
        member.call(preview(synthetic)).andExpect(status().isNotFound());
        member.call(accept(synthetic)).andExpect(status().isNotFound());

        member.call(accept(real)).andExpect(status().is2xxSuccessful());
        first.call(accept(synthetic)).andExpect(status().is2xxSuccessful());
        expectConnected();
    }

    /** Even a row written past every check above gives neither side any access. */
    @Test
    void aStoredConnectionAcrossTheBoundaryIsNeverValid() throws Exception {
        String link = connect(trainer, member);
        member.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1));
        jdbc.update("UPDATE trainer_links SET member_id = ?, member_epoch ="
            + " (SELECT access_epoch FROM user_profiles WHERE user_id = ?) WHERE link_id = ?", first.id, first.id, link);
        jdbc.update("UPDATE trainer_memberships SET member_id = ?, member_epoch ="
            + " (SELECT access_epoch FROM user_profiles WHERE user_id = ?) WHERE link_id = ?", first.id, first.id, link);

        trainer.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        trainer.call(get("/api/trainer/shares/received/" + link)).andExpect(status().is4xxClientError());
        trainer.call(get("/api/trainer/pt/links/" + link + "/sessions/summary")).andExpect(status().is4xxClientError());
        first.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].linkId").value(onlyLink(first)));
    }

    @Test
    void administrationTreatsTheSyntheticAccountsAsMissing() throws Exception {
        var before = allRows();
        String reason = "{\"reasonCode\":\"OTHER\"}";
        for (Persona persona : personas()) {
            String account = "/api/admin/accounts/" + persona.id;
            owner.call(get(account)).andExpect(status().isNotFound());
            for (String role : List.of("ADMIN", "TRAINER", "MEMBER")) {
                owner.call(submit(account + "/role", json.createObjectNode().put("role", role)))
                    .andExpect(status().isNotFound());
            }
            for (String path : List.of(account + "/suspend", account + "/restore",
                "/api/admin/trainers/" + persona.id + "/revoke")) {
                owner.call(post(path).contentType(MediaType.APPLICATION_JSON).content(reason))
                    .andExpect(status().isNotFound());
            }
            owner.call(get(CAPACITY, persona.id)).andExpect(status().isNotFound());
            owner.call(put(CAPACITY, persona.id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"maxMembers\":5}")).andExpect(status().isNotFound());
        }
        for (String search : List.of("{\"queryType\":\"NICKNAME_PREFIX\",\"query\":\"샌드박스\"}",
            "{\"queryType\":\"EMAIL_EXACT\",\"query\":\"" + users.findById(first.id).orElseThrow().getEmail() + "\"}")) {
            owner.call(post("/api/admin/accounts/search").contentType(MediaType.APPLICATION_JSON).content(search))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.content").isEmpty());
        }
        int real = jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles WHERE is_deleted = 0"
            + " AND sandbox_owner_id IS NULL", Integer.class);
        owner.call(post("/api/admin/accounts/search").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(jsonPath("$.totalElements").value(real));
        assertThat(allRows()).isEqualTo(before);
    }

    @Test
    void aSyntheticNicknameNeverBlocksARealMember() throws Exception {
        // The real member keeps the name in the shared database, and SwitchedSandboxTest runs this again there.
        String wanted = nickname("wanted-" + UUID.randomUUID());
        first.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(wanted))
            .andExpect(status().isOk());
        member.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(wanted))
            .andExpect(status().isOk());
        // The reverse stays closed: a persona cannot take a real member's name.
        second.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content(wanted))
            .andExpect(status().is4xxClientError());
    }

    // ---------------------------------------------------------------- reset

    @Test
    void resetReturnsToTheStartingStateAndTouchesNothingElse() throws Exception {
        String realLink = connect(trainer, member);
        logDiet(member, "real-meal");
        finishWorkout(member, playerPayload(member, saveRoutine(member)));
        logWeights(member, trainer, realLink);
        logDiet(owner, "owner-meal");
        saveRoutine(owner);
        var others = rows(personaIds(), false);
        var start = counts(rows(personaIds(), true));
        var profiles = profiles();

        useEveryFeature();
        assertThat(counts(rows(personaIds(), true))).isNotEqualTo(start);
        reset().andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true))
            .andExpect(jsonPath("$.personas[1].nickname").value("샌드박스 회원 1"));

        assertThat(rows(personaIds(), false)).as("No other row changed, and no orphan was left").isEqualTo(others);
        assertThat(counts(rows(personaIds(), true))).as("Only the starting rows are left").isEqualTo(start);
        assertThat(profiles()).as("The same accounts, back to their first profile").isEqualTo(profiles);
        expectConnected();
        member.call(get(LINKS)).andExpect(jsonPath("$[0].linkId").value(realLink));
        first.call(get("/api/routines/finals")).andExpect(jsonPath("$.content").isEmpty());
        // The sandbox works again straight away.
        first.call(accept(invite(coach))).andExpect(status().is2xxSuccessful());
    }

    @Test
    void resetNeedsAnExplicitConfirmation() throws Exception {
        logDiet(first, "keep-me");
        var before = allRows();
        for (String content : List.of("{}", "{\"confirmed\":false}", "{\"confirmed\":null}")) {
            owner.call(post(SANDBOX + "/reset").contentType(MediaType.APPLICATION_JSON).content(content))
                .andExpect(status().isBadRequest());
        }
        owner.call(post(SANDBOX + "/reset")).andExpect(status().is4xxClientError());
        assertThat(allRows()).isEqualTo(before);
    }

    /** Consent has a daily limit of its own. Resetting must not run into it, nor use up another account's. */
    @Test
    void resettingManyTimesADayKeepsWorking() throws Exception {
        for (int i = 0; i < 25; i++) {
            reset().andExpect(status().isOk());
        }
        expectConnected();
        for (String purpose : List.of("SENSITIVE", "QUALITY")) {
            agree(first, purpose);
        }
    }

    /** Withdrawing consent and disconnecting are real inside the sandbox. Reset is the way back. */
    @Test
    void resetRepairsAClosedConnection() throws Exception {
        first.call(delete("/api/trainer/privacy/consents/SERVICE")).andExpect(status().isOk());
        coach.call(delete(LINKS + "/{id}", onlyLink(second))).andExpect(status().isNoContent());
        coach.call(get(LINKS)).andExpect(jsonPath("$.length()").value(8));
        for (Persona closed : List.of(first, second)) {
            closed.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
        }
        reset().andExpect(status().isOk());
        expectConnected();
    }

    @Test
    void aCollisionChangesNothingAndCanBeRetried() throws Exception {
        logDiet(first, "keep-me");
        var before = allRows();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var answer = transaction.execute(status -> {
                lockOwnerRow();
                try {
                    return pool.submit(() -> reset().andReturn().getResponse()).get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(answer.getStatus()).isEqualTo(409);
            assertThat(answer.getContentAsString()).contains("SANDBOX_BUSY");
        }
        assertThat(allRows()).isEqualTo(before);
        reset().andExpect(status().isOk());
    }

    @Test
    void anOwnerWhoLosesTheIdentityWhileWaitingCannotReset() throws Exception {
        logDiet(first, "keep-me");
        try (var pool = Executors.newSingleThreadExecutor()) {
            var waiting = transaction.execute(status -> {
                lockOwnerRow();
                var reset = pool.submit(() -> reset().andReturn().getResponse().getStatus());
                try {
                    Thread.sleep(300); // past the first check and waiting for the row
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                assertThat(reset.isDone()).isFalse();
                jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?",
                    "moved-" + UUID.randomUUID(), owner.id);
                return reset;
            });
            assertThat(waiting.get(30, TimeUnit.SECONDS)).isEqualTo(403);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM diet_logs WHERE user_id = ?", Integer.class, first.id))
            .isOne();
    }

    private void lockOwnerRow() {
        jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", owner.id);
    }

    // ---------------------------------------------------------------- helpers

    private static List<MockHttpServletRequestBuilder> controls() {
        return List.of(get(SANDBOX), post(SANDBOX),
            post(SANDBOX + "/reset").contentType(MediaType.APPLICATION_JSON).content(CONFIRMED));
    }

    private static String nickname(String value) {
        return "{\"nickname\":\"" + value + "\"}";
    }

    private void expectConnected() throws Exception {
        coach.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(10));
        for (Persona persona : members) {
            persona.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].linkId").value(onlyLink(persona)));
        }
        coach.call(get(MEMBERS + "/capacity")).andExpect(status().isOk()).andExpect(jsonPath("$.maxMembers").value(10))
            .andExpect(jsonPath("$.activeCount").value(10)).andExpect(jsonPath("$.remaining").value(0));
    }

    private String logDiet(Actor actor, String food) throws Exception {
        actor.call(post(DIET_LOGS).contentType(MediaType.APPLICATION_JSON).content(json.createArrayNode()
            .add(json.createObjectNode().put("logDate", today().toString()).put("foodName", food).put("kcal", 100)
                .put("source", "manual")).toString())).andExpect(status().isCreated());
        return jdbc.queryForObject("SELECT id FROM diet_logs WHERE user_id = ? AND food_name = ?",
            String.class, actor.id, food);
    }

    private String issueCode(Actor trainer) throws Exception {
        return body(trainer.call(post(MEMBERS + "/code")).andExpect(status().is2xxSuccessful()))
            .required("code").asText();
    }

    private MockHttpServletRequestBuilder application(String code) {
        return submit(MEMBERS + "/applications", json.createObjectNode().put("code", code));
    }

    private String answer(Actor actor, MockHttpServletRequestBuilder call) throws Exception {
        var response = actor.call(call).andReturn().getResponse();
        var error = (ObjectNode) json.readTree(response.getContentAsByteArray());
        error.remove("timestamp");
        return response.getStatus() + " " + error;
    }

    private List<Map<String, Object>> memberships() {
        return jdbc.queryForList("SELECT application_id, trainer_id, member_id, status FROM trainer_memberships"
            + " ORDER BY application_id");
    }

    private JsonNode invite(Actor trainer) throws Exception {
        return body(trainer.call(submit(INVITES, json.createObjectNode().put("routineFinalId", saveRoutine(trainer))))
            .andExpect(status().is2xxSuccessful()));
    }

    private MockHttpServletRequestBuilder preview(JsonNode invite) {
        return submit(INVITES + "/preview", json.createObjectNode().set("code", invite.required("code")));
    }

    private MockHttpServletRequestBuilder accept(JsonNode invite) {
        return submit(INVITES + "/accept", json.createObjectNode().put("confirmed", true)
            .put("inviteId", invite.required("inviteId").asText()).set("code", invite.required("code")));
    }

    private void agree(Actor actor, String purpose) throws Exception {
        for (var state : body(actor.call(get("/api/trainer/privacy/consents"))).required("consents")) {
            if (state.required("purpose").asText().equals(purpose)) {
                actor.call(put("/api/trainer/privacy/consents/" + purpose).contentType(MediaType.APPLICATION_JSON)
                    .content(json.createObjectNode().put("confirmed", true).set("version", state.required("version"))
                        .toString())).andExpect(status().isOk());
                return;
            }
        }
        throw new AssertionError("Missing " + purpose);
    }

    private Map<String, Integer> counts(Map<String, List<String>> rows) {
        return rows.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().size()));
    }

    /** Everything on the account rows except the epoch and the update time. */
    private List<Map<String, Object>> profiles() {
        var accounts = jdbc.queryForList("SELECT * FROM user_profiles WHERE sandbox_owner_id = ? ORDER BY user_id", owner.id);
        accounts.forEach(account -> {
            account.keySet().removeAll(List.of("ACCESS_EPOCH", "UPDATED_AT"));
            account.keySet().removeAll(List.of("access_epoch", "updated_at"));
        });
        return accounts;
    }

    /** One row in every weight table, written directly. Feedback and prescriptions do not name an account themselves. */
    private void logWeights(Actor lifter, Actor trainer, String link) {
        String recommendation = UUID.randomUUID().toString();
        String permission = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO weight_equipment (equipment_id, user_id, gym_name, machine_alias, exercise_id, unit_kg,"
            + " weights_kg, created_at, updated_at) VALUES (RANDOM_UUID(), ?, 'gym', 'machine', '47', 2.5, '20,22.5',"
            + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", lifter.id);
        jdbc.update("INSERT INTO weight_analytics_consents (user_id, enabled, access_epoch, changed_at)"
            + " VALUES (?, 1, 0, CURRENT_TIMESTAMP)", lifter.id);
        jdbc.update("INSERT INTO weight_recommendations (recommendation_id, user_id, exercise_id, weight_kg, exploration,"
            + " blocked, engine_version, created_at) VALUES (?, ?, '47', 20, 0, 0, 'synthetic', CURRENT_TIMESTAMP)",
            recommendation, lifter.id);
        jdbc.update("INSERT INTO weight_feedback (recommendation_id, decision, recorded_at)"
            + " VALUES (?, 'ACCEPTED', CURRENT_TIMESTAMP)", recommendation);
        jdbc.update("INSERT INTO weight_trainer_permissions (member_id, permission_id, trainer_id, link_id,"
            + " share_consent_id, granted_at) VALUES (?, ?, ?, ?, RANDOM_UUID(), CURRENT_TIMESTAMP)",
            lifter.id, permission, trainer.id, link);
        jdbc.update("INSERT INTO weight_trainer_prescriptions (permission_id, exercise_id, weight_kg, updated_at)"
            + " VALUES (?, '47', 20, CURRENT_TIMESTAMP)", permission);
    }

    /** One write through each kind of screen, so that a reset has something to remove everywhere. */
    private void useEveryFeature() throws Exception {
        first.call(put(PROFILE).contentType(MediaType.APPLICATION_JSON).content("""
            {"nickname":"edited","gender":"MALE","birthDate":"1990-01-01","notes":"edited","goalType":"strength",
             "splitType":"custom","splitLabel":"edited","experienceLevel":"advanced","trainingDaysPerWeek":6,
             "bodyWeightKg":70,"bodyFatPct":15,"availableDays":["MON"],"equipmentAccess":["BARBELL"],
             "unpreferredExerciseIds":["1"],"preferredExerciseIds":["2"]}
            """)).andExpect(status().isOk());
        logDiet(first, "sandbox-meal");
        first.call(put("/api/nutrition-targets/me").contentType(MediaType.APPLICATION_JSON)
            .content("{\"kcalGoal\":2000}")).andExpect(status().is2xxSuccessful());

        String routine = saveRoutine(first);
        String another = saveRoutine(first);
        first.call(post("/api/programs").contentType(MediaType.APPLICATION_JSON).content(
            "{\"name\":\"program\",\"routineFinalIds\":[\"" + routine + "\",\"" + another + "\"]}"))
            .andExpect(status().isCreated());
        String workout = finishWorkout(first, playerPayload(first, routine));

        first.call(accept(invite(coach))).andExpect(status().is2xxSuccessful());
        issueCode(coach);
        agree(first, "SENSITIVE");
        agree(first, "QUALITY");
        jdbc.update("INSERT INTO trainer_privacy_corrections (subject_key, occurred_on, feature, correction_type)"
            + " SELECT subject_key, ?, 'ROUTINE', 'SET_COUNT_CHANGED' FROM trainer_privacy_consents"
            + " WHERE user_id = ? AND purpose = 'QUALITY'", today(), first.id);

        String link = onlyLink(first);
        String shares = "/api/trainer/shares";
        String consent = shares + "/links/" + link + "/consent";
        JsonNode notice = body(first.call(get(consent)).andExpect(status().isOk()));
        first.call(put(consent).contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
            .put("confirmed", true).set("noticeVersion", notice.required("noticeVersion")).toString()))
            .andExpect(status().isOk());
        var item = json.createObjectNode().put("linkId", link).put("itemType", "WORKOUT").put("itemId", workout);
        JsonNode preview = body(first.call(submit(shares + "/preview", item)).andExpect(status().isOk()));
        item.put("confirmed", true);
        item.set("noticeVersion", preview.required("noticeVersion"));
        item.set("previewHash", preview.required("previewHash"));
        String share = body(first.call(submit(shares, item)).andExpect(status().isOk())).required("shareId").asText();
        coach.call(get(shares + "/received/" + link + "/" + share)).andExpect(status().isOk());

        String coaching = "/api/trainer/coaching";
        coach.call(submit(coaching + "/links/" + link + "/shares/" + share + "/comments", json.createObjectNode()
            .put("requestId", UUID.randomUUID().toString()).put("body", "comment"))).andExpect(status().is2xxSuccessful());
        first.call(put(coaching + "/me/check-ins/" + today()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"energy\":3,\"sleepQuality\":3,\"soreness\":3,\"confirmed\":true}"))
            .andExpect(status().is2xxSuccessful());

        String pt = "/api/trainer/pt/links/" + link;
        coach.call(submit(pt + "/appointments", json.createObjectNode().put("date", today().plusDays(7).toString())
            .put("startTime", "10:00").put("endTime", "11:00"))).andExpect(status().isCreated());
        coach.call(submit(pt + "/sessions/grants", json.createObjectNode().put("version", 0)
            .put("requestId", UUID.randomUUID().toString()).put("quantity", 10))).andExpect(status().is2xxSuccessful());
        logWeights(first, coach, link);

        for (String table : List.of("diet_logs", "nutrition_targets", "routine_programs", "routine_finals",
            "routine_drafts", "workout_sessions", "trainer_invites", "trainer_member_codes", "trainer_share_consents",
            "trainer_coaching_comments", "trainer_coaching_notices", "trainer_coaching_checkins",
            "trainer_pt_appointments", "trainer_pt_session_events", "weight_equipment", "weight_recommendations",
            "weight_analytics_consents", "weight_trainer_permissions")) {
            assertThat(rows(personaIds(), true).entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(table)).findFirst().orElseThrow().getValue())
                .as(table).isNotEmpty();
        }
    }
}
