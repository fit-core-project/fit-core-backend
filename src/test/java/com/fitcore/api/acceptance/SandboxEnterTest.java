package com.fitcore.api.acceptance;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import jakarta.servlet.http.Cookie;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.proof.LoginProofStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/v1/admin/sandbox/enter and the token it returns, through the real filter chain, login sessions and H2 rows.
 * SwitchedSandboxTest and its siblings replay the feature journeys with the same token.
 */
@TestPropertySource(properties = {"app.frontend-url=http://localhost:3000", "fit.trainer.help.enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true", "fit.trainer.analytics-enabled=true"})
class SandboxEnterTest extends SandboxJourneySupport {
    private static final String ENTER = SANDBOX + "/enter";
    private static final String SESSION = "/api/v1/auth/session/";
    private static final String ORIGIN = "http://localhost:3000";
    private static final String COOKIE = "__Host-fitcore_session";

    @Autowired LoginProofStore loginProofs;
    @Value("${jwt.secret}") String secret;

    /** @param cookie the refresh credential, as the browser would hold it */
    private record Session(String access, String cookie) {
    }

    // ---------------------------------------------------------------- the answer

    @Test
    void theAnswerIsTheContractAndTheTokenNamesNobodyButItsOwnPersona() throws Exception {
        Session session = exchange(login());
        Claims ownersClaims = claims(session.access());
        var before = allRows();

        for (Persona persona : personas()) {
            Instant asked = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            var response = enter(session.access(), persona.key.name()).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(header().doesNotExist(SandboxFilter.HEADER)).andReturn().getResponse();
            JsonNode answer = json.readTree(response.getContentAsByteArray());

            assertThat(answer.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("accessToken", "persona", "userId", "expiresAt");
            assertThat(answer.required("persona").asText()).isEqualTo(persona.key.name());
            assertThat(answer.required("userId").asText()).isEqualTo(persona.id)
                .isEqualTo(UUID.fromString(persona.id).toString());
            assertThat(answer.required("expiresAt").asText()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ");
            Instant expiresAt = Instant.parse(answer.required("expiresAt").asText());
            assertThat(expiresAt).isBetween(asked.plus(15, ChronoUnit.MINUTES), Instant.now().plus(15, ChronoUnit.MINUTES));

            String[] parts = answer.required("accessToken").asText().split("\\.");
            JsonNode token = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            assertThat(token.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("sub", "uid", "aep", "sandbox", "ref", "iat", "exp");
            assertThat(token.required("uid").asText()).isEqualTo(persona.id);
            assertThat(token.required("sub").asText()).isEqualTo(persona.id);
            assertThat(token.required("sandbox").asText()).isEqualTo(persona.key.name());
            assertThat(token.required("exp").asLong()).isEqualTo(expiresAt.getEpochSecond());
            assertThat(token.required("exp").asLong() - token.required("iat").asLong()).isLessThanOrEqualTo(900);

            // Everything readable: the body, both JSON parts of the token and the raw bytes of the sealed claim.
            String readable = response.getContentAsString() + decode(parts[0]) + decode(parts[1]);
            List<String> secrets = new ArrayList<>(personaIds());
            secrets.remove(persona.id);
            secrets.addAll(List.of(owner.id, ownersClaims.getSubject(), ownersClaims.get("sid", String.class),
                ownersClaims.get("ls", String.class), session.access(), session.cookie(), H2_SUBJECT));
            assertThat(readable + decode(token.required("ref").asText())).doesNotContain(secrets);
            assertThat(readable).as("No email of anyone").doesNotContain("@");
        }
        assertThat(allRows()).as("Nothing is stored").isEqualTo(before);
        assertThat(personaToken(SandboxPersona.TRAINER)).isNotEqualTo(personaToken(SandboxPersona.TRAINER));
    }

    @Test
    void onlyTheOwnersOwnLoginMayEnter() throws Exception {
        owner.call(submit("/api/admin/accounts/" + otherMember.id + "/role",
            json.createObjectNode().put("role", "ADMIN"))).andExpect(status().isNoContent());
        Actor delegate = new Actor(users.findById(otherMember.id).orElseThrow(),
            socialAccounts.findByUserUserId(otherMember.id).getFirst().getId());
        delegate.call(get("/api/admin/audit-logs")).andExpect(status().isOk());
        Actor unnamedOwnerLogin = new Actor(users.findById(owner.id).orElseThrow(), null);

        var before = allRows();
        for (Actor other : List.of(member, trainer, delegate, unnamedOwnerLogin)) {
            for (SandboxPersona key : SandboxPersona.values()) {
                enter(other, key.name()).andExpect(status().isForbidden());
                withHeader(other, key.name(), post(ENTER).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"persona\":\"TRAINER\"}")).andExpect(status().isForbidden());
            }
        }
        mvc.perform(post(ENTER).contentType(MediaType.APPLICATION_JSON).content("{\"persona\":\"TRAINER\"}"))
            .andExpect(status().isUnauthorized());
        first.callWithOwnToken(post(ENTER).contentType(MediaType.APPLICATION_JSON).content("{\"persona\":\"TRAINER\"}"))
            .andExpect(status().isUnauthorized());
        // A persona can neither extend itself nor move to another one.
        for (SandboxPersona key : SandboxPersona.values()) {
            enter(personaToken(SandboxPersona.MEMBER_1), key.name()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"));
        }
        assertThat(allRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "null", "[]", "{\"persona\":null}", "{\"persona\":\"\"}", "{\"persona\":0}",
        "{\"persona\":\"0\"}", "{\"persona\":true}", "{\"persona\":[\"TRAINER\"]}", "{\"persona\":\"trainer\"}",
        "{\"persona\":\" TRAINER\"}", "{\"persona\":\"TRAINER\\n\"}", "{\"persona\":\"MEMBER_0\"}",
        "{\"persona\":\"MEMBER_11\"}", "{\"persona\":\"MEMBER_01\"}", "{\"persona\":\"MEMBER_\"}",
        "{\"persona\":\"MEMBER_10\\n\"}", "{\"persona\":\"XMEMBER_10\"}",
        "{\"persona\":\"ADMIN\"}", "{\"persona\":\"TRAINER,MEMBER_1\"}", "{\"key\":\"TRAINER\"}"})
    void anythingButOneExactPersonaIsABadRequest(String content) throws Exception {
        owner.call(post(ENTER).contentType(MediaType.APPLICATION_JSON).content(content))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("C001"));
    }

    /** The body can only name a persona. An account in it is ignored, whoever it is. */
    @Test
    void noInputCanChooseAnAccount() throws Exception {
        owner.call(post(ENTER).contentType(MediaType.APPLICATION_JSON).content(json.createObjectNode()
                .put("persona", "MEMBER_1").put("userId", member.id).put("ownerId", member.id).toString()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.userId").value(first.id));
        enter(owner, member.id).andExpect(status().isBadRequest());
        enter(owner, first.id).andExpect(status().isBadRequest());
    }

    @Test
    void enteringNeverCreatesTheSandbox() throws Exception {
        Actor next = registerOperator();
        var before = allRows();
        for (SandboxPersona key : SandboxPersona.values()) {
            enter(next, key.name()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
        }
        assertThat(allRows()).isEqualTo(before);
        next.call(post(SANDBOX)).andExpect(status().isOk());
        enter(next, "MEMBER_1").andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- what the token opens

    /** Every screen of both roles, without the header. No answer may mention the owner. */
    @Test
    void theTokenAloneOpensEveryScreenAsItsPersonaAndNeverMentionsTheOwner() throws Exception {
        String ownersEmail = users.findById(owner.id).orElseThrow().getEmail();
        String day = today().toString();
        List<String> everyone = List.of(ME, PROFILE, "/api/profile/check-nickname/anything", "/api/users/condition",
            "/api/users/preferences", DIET_LOGS + "/summary?date=" + day,
            DIET_LOGS + "/daily-summary?from=" + day + "&to=" + day, "/api/nutrition-targets/me",
            "/api/routines/finals", "/api/programs", "/api/workouts/recent", "/api/workouts/prs",
            "/api/workouts/attendance", "/api/exercises/catalog", LINKS, "/api/trainer/privacy/consents",
            "/api/trainer/ai-budget/me", "/api/trainer/coaching/notices", "/api/weight/equipment",
            "/api/v1/ai/readiness");
        List<String> members = List.of(MEMBERS + "/applications", "/api/trainer/coaching/me/check-ins",
            "/api/weight/sharing", "/api/weight/prescriptions", "/api/weight/feedback", "/api/weight/analytics-consent");
        List<String> trainers = List.of(MEMBERS, MEMBERS + "/capacity", INVITES, "/api/trainer/help/guides");

        for (Persona persona : personas()) {
            String token = personaToken(persona.key);
            String link = onlyLink(persona == coach ? first : persona);
            List<String> screens = new ArrayList<>(everyone);
            screens.addAll(persona == coach ? trainers : members);
            screens.addAll(List.of("/api/trainer/pt/links/" + link + "/sessions/summary",
                "/api/trainer/pt/links/" + link + "/sessions/history",
                "/api/trainer/coaching/links/" + link + "/threads"));
            for (String screen : screens) {
                var response = withToken(token, get(screen)).andReturn().getResponse();
                // 204: this persona has not set a nutrition target yet.
                assertThat(response.getStatus()).as("%s %s", persona.key, screen).isIn(200, 204);
                assertThat(response.getHeader(SandboxFilter.HEADER)).as(screen).isEqualTo(persona.key.name());
                assertThat(response.getContentAsString()).as(screen).doesNotContain(owner.id, ownersEmail);
            }
            withToken(token, get(ME)).andExpect(jsonPath("$.role").value(persona.key.getRole().name()))
                .andExpect(jsonPath("$.owner").value(false));
            withToken(token, get("/api/trainer/ai-budget/me"))
                .andExpect(jsonPath("$.quotaScope").value(persona == coach ? "SANDBOX_TRAINER" : "SANDBOX_MEMBER"))
                .andExpect(jsonPath("$.unlimited").value(true));
        }
        withToken(personaToken(SandboxPersona.TRAINER), post("/api/trainer/help/search")
            .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"회원\"}")).andExpect(status().isOk());
        withToken(personaToken(SandboxPersona.MEMBER_1), get("/api/trainer/help/guides")).andExpect(status().isForbidden());
    }

    @Test
    void preferencesAndRecordsWrittenWithTheTokenStayWithThatPersona() throws Exception {
        String token = personaToken(SandboxPersona.MEMBER_1);
        var owners = body(owner.call(get(PROFILE)));
        withToken(token, put(PROFILE).contentType(MediaType.APPLICATION_JSON)
            .content("{\"notes\":\"switched\",\"preferredExerciseIds\":[\"47\"],\"trainingDaysPerWeek\":5}"))
            .andExpect(status().isOk());
        withToken(token, put("/api/nutrition-targets/me").contentType(MediaType.APPLICATION_JSON)
            .content("{\"kcalGoal\":2100}")).andExpect(status().is2xxSuccessful());

        withToken(token, get("/api/users/preferences")).andExpect(status().isOk())
            .andExpect(jsonPath("$.weeklyFrequency").value(5));
        assertThat(jdbc.queryForObject("SELECT notes FROM user_profiles WHERE user_id = ?", String.class, first.id))
            .isEqualTo("switched");
        assertThat(jdbc.queryForList("SELECT user_id FROM nutrition_targets WHERE kcal_goal = 2100", String.class))
            .containsOnly(first.id);
        assertThat(body(owner.call(get(PROFILE)))).as("Discarding the token is the way back").isEqualTo(owners);
        withHeader(owner, "MEMBER_1", get(PROFILE)).andExpect(jsonPath("$.notes").value("switched"));
    }

    @ParameterizedTest
    @CsvSource({
        "GET, /api/v1/admin/sandbox", "POST, /api/v1/admin/sandbox", "POST, /api/v1/admin/sandbox/reset",
        "POST, /api/v1/admin/sandbox/enter", "GET, /api/v1/admin/other", "GET, /api/admin/audit-logs",
        "POST, /api/admin/accounts/search", "GET, /api/admin/ai-budget", "GET, /api/admin/exercises",
        "GET, /api/dev/logs", "DELETE, /api/profile/me", "PATCH, /api/profile/me", "GET, /api/profile/me/",
        "POST, /api/v1/auth/session/refresh", "POST, /api/v1/auth/session/logout", "GET, /api/v1/auth/agreements",
        "POST, /api/v1/auth/agreements", "POST, /api/v1/auth/set-link-mode", "GET, /api/v1/auth/owner-link/providers",
        "POST, /api/v1/auth/owner-link/google/start", "POST, /api/v1/auth/owner-link/open",
        "POST, /api/v1/auth/owner-link/google/confirm", "DELETE, /api/v1/auth/owner-link/google",
        "POST, /api/trainer-applications/me", "POST, /api/v1/ai/readiness", "GET, /api/v1/ai/other",
        "POST, /api/exercises/catalog", "GET, /api/weights", "GET, /api/trainers", "GET, /api/some-later-feature",
        "GET, /api/health", "GET, /swagger-ui.html", "GET, /v3/api-docs", "GET, /error", "GET, /"
    })
    void everythingElseIsForbiddenToAPersona(String method, String path) throws Exception {
        String accounts = accountRows();
        for (SandboxPersona key : List.of(SandboxPersona.TRAINER, SandboxPersona.MEMBER_1, SandboxPersona.MEMBER_10)) {
            withToken(personaToken(key), request(HttpMethod.valueOf(method), path)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true,\"persona\":\"MEMBER_2\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SANDBOX_ROUTE_BLOCKED"))
                .andExpect(jsonPath("$.status").value(403)).andExpect(header().doesNotExist(SandboxFilter.HEADER));
        }
        assertThat(accountRows()).isEqualTo(accounts);
        owner.call(get(PROFILE)).andExpect(status().isOk());
    }

    @Test
    void theOldHeaderIsNeverAcceptedTogetherWithTheToken() throws Exception {
        String token = personaToken(SandboxPersona.MEMBER_1);
        var before = allRows();
        for (String value : List.of("MEMBER_1", "MEMBER_2", "TRAINER", "", " ", "nonsense", owner.id)) {
            for (String path : List.of(PROFILE, SANDBOX, "/api/v1/ai/readiness")) {
                withToken(token, put(path).header(SandboxFilter.HEADER, value).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"mixed\"}"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SANDBOX_HEADER_MIXED"))
                    .andExpect(header().doesNotExist(SandboxFilter.HEADER));
            }
        }
        assertThat(allRows()).isEqualTo(before);
        withToken(token, get(PROFILE)).andExpect(status().isOk());
        first.call(get(PROFILE)).andExpect(status().isOk()); // the header panel still works beside it
    }

    // ---------------------------------------------------------------- the owner's login

    /** Entering hands out nothing that touches the owner's session, even when the browser still sends its cookie. */
    @Test
    void aPersonaCanNeitherRefreshNorEndTheOwnersSession() throws Exception {
        Session session = exchange(login());
        String token = token(session.access(), "MEMBER_1");
        var sessions = jdbc.queryForList("SELECT * FROM login_sessions").toString();
        for (String action : List.of("refresh", "logout")) {
            withToken(token, post(SESSION + action).header(HttpHeaders.ORIGIN, ORIGIN)
                    .cookie(new Cookie(COOKIE, session.cookie())))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        // Neither as the login code nor, had it ever been stored as a login, behind one.
        for (String code : List.of(token, loginProofs.issue(token))) {
            withToken(code, post(SESSION + "exchange").header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().is4xxClientError()).andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        }
        assertThat(jdbc.queryForList("SELECT * FROM login_sessions").toString()).isEqualTo(sessions);
        withToken(session.access(), get(PROFILE)).andExpect(status().isOk());
        withToken(refresh(session.cookie()).access(), get(PROFILE)).andExpect(status().isOk());
    }

    @Test
    void theTokenFollowsTheLoginThatEnteredThroughRotationLogoutAndANewLogin() throws Exception {
        Session session = exchange(login());
        String entered = token(session.access(), "MEMBER_1");
        Session otherDevice = exchange(login());
        String enteredElsewhere = token(otherDevice.access(), "MEMBER_1");

        Session rotated = refresh(session.cookie());
        withToken(entered, get(PROFILE)).andExpect(status().isOk());
        String afterRotation = token(rotated.access(), "MEMBER_10");
        withToken(afterRotation, get(PROFILE)).andExpect(status().isOk());

        mvc.perform(post(SESSION + "logout").header(HttpHeaders.ORIGIN, ORIGIN)
            .cookie(new Cookie(COOKIE, rotated.cookie()))).andExpect(status().isNoContent());
        expectEnded(entered);
        expectEnded(afterRotation);
        withToken(enteredElsewhere, get(PROFILE)).andExpect(status().isOk());

        // Signing in again gives new tokens and never revives the old ones.
        Session again = exchange(login());
        withToken(token(again.access(), "MEMBER_1"), get(PROFILE)).andExpect(status().isOk());
        expectEnded(entered);
    }

    /** Entered with the login's first token, before it became a session. It must follow that session from then on. */
    @Test
    void aTokenFromAnUnexchangedLoginEndsWithTheSessionItBecomes() throws Exception {
        String login = login();
        String entered = token(login, "MEMBER_1");
        Session session = exchange(login);
        withToken(entered, get(PROFILE)).andExpect(status().isOk());
        mvc.perform(post(SESSION + "logout").header(HttpHeaders.ORIGIN, ORIGIN)
            .cookie(new Cookie(COOKIE, session.cookie()))).andExpect(status().isNoContent());
        expectEnded(entered);
    }

    @Test
    void aStolenCredentialOrAnExpiredSessionEndsTheTokenToo() throws Exception {
        Session stolen = exchange(login());
        String entered = token(stolen.access(), "MEMBER_1");
        jdbc.update("UPDATE login_sessions SET rotated_at = ? WHERE user_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5), owner.id);
        refresh(stolen.cookie());
        jdbc.update("UPDATE login_sessions SET rotated_at = ? WHERE user_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5), owner.id);
        withToken(entered, get(PROFILE)).andExpect(status().isOk());
        mvc.perform(post(SESSION + "refresh").header(HttpHeaders.ORIGIN, ORIGIN)
            .cookie(new Cookie(COOKIE, stolen.cookie()))).andExpect(status().isUnauthorized());
        expectEnded(entered);

        Session old = exchange(login());
        String enteredLate = token(old.access(), "MEMBER_1");
        jdbc.update("UPDATE login_sessions SET expires_at = ? WHERE user_id = ? AND revoked_at IS NULL",
            LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1), owner.id);
        expectEnded(enteredLate);
    }

    /** Each of these ends the owner's authority without touching the persona. */
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE social_accounts SET provider_id = CONCAT('moved-', id) WHERE user_id = ?",
        "DELETE FROM social_accounts WHERE user_id = ?",
        "UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?",
        "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
        "UPDATE user_profiles SET access_epoch = access_epoch + 1, min_token_epoch = access_epoch + 1 WHERE user_id = ?",
        "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?"})
    void theOwnerIsVerifiedOnEveryRequest(String change) throws Exception {
        Session session = exchange(login());
        List<String> entered = List.of(token(session.access(), "TRAINER"), token(session.access(), "MEMBER_1"),
            token(session.access(), "MEMBER_10"));
        for (String token : entered) {
            withToken(token, get(PROFILE)).andExpect(status().isOk());
        }
        assertThat(jdbc.update(change, owner.id)).isOne();
        for (String token : entered) {
            expectEnded(token);
        }
    }

    @Test
    void theTokenNeverOutlivesTheOwnersToken() throws Exception {
        Claims claims = claims(login());
        Instant end = Instant.now().plusSeconds(4).truncatedTo(ChronoUnit.SECONDS);
        claims.put("exp", end.getEpochSecond());
        String ending = Jwts.builder().setClaims(claims).signWith(key(), SignatureAlgorithm.HS512).compact();

        JsonNode answer = body(enter(ending, "MEMBER_1").andExpect(status().isOk()));
        assertThat(Instant.parse(answer.required("expiresAt").asText())).isEqualTo(end);
        String token = answer.required("accessToken").asText();
        withToken(token, get(PROFILE)).andExpect(status().isOk());

        Thread.sleep(Math.max(0, end.toEpochMilli() - System.currentTimeMillis()) + 50);
        expectEnded(token);
        enter(ending, "MEMBER_1").andExpect(status().isUnauthorized());
    }

    // ---------------------------------------------------------------- the persona

    @Test
    void aResetEndsEveryTokenAndTheSameAccountsCanBeEnteredAgain() throws Exception {
        List<String> before = new ArrayList<>();
        for (SandboxPersona key : SandboxPersona.values()) {
            before.add(personaToken(key));
        }
        reset().andExpect(status().isOk());
        for (String token : before) {
            expectEnded(token);
        }
        for (Persona persona : personas()) {
            enter(owner, persona.key.name()).andExpect(status().isOk()).andExpect(jsonPath("$.userId").value(persona.id));
            withToken(personaToken(persona.key), get(PROFILE)).andExpect(status().isOk());
        }
        for (String token : before) {
            expectEnded(token);
        }
    }

    /** The row must still be this owner's, the same persona, the same account and active. */
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?",
        "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
        "UPDATE user_profiles SET sandbox_owner_id = '00000000-0000-0000-0000-000000000000' WHERE user_id = ?",
        "UPDATE user_profiles SET sandbox_owner_id = NULL, sandbox_persona = NULL WHERE user_id = ?",
        "DELETE FROM user_profiles WHERE user_id = ?"})
    void aMissingOrChangedMappingEndsTheToken(String change) throws Exception {
        String changed = personaToken(SandboxPersona.MEMBER_2);
        String other = personaToken(SandboxPersona.MEMBER_1);
        if (change.startsWith("DELETE")) {
            clearRowsOf(second);
        }
        assertThat(jdbc.update(change, second.id)).isOne();
        expectEnded(changed);
        withToken(other, get(PROFILE)).andExpect(status().isOk());
    }

    @Test
    void aPersonaKeyThatNowBelongsToAnotherAccountIsNotFollowed() throws Exception {
        String token = personaToken(SandboxPersona.MEMBER_1);
        String mark = "UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?";
        jdbc.update(mark, UUID.randomUUID().toString(), "MEMBER_2", second.id);
        jdbc.update(mark, owner.id, "MEMBER_2", first.id);
        jdbc.update(mark, owner.id, "MEMBER_1", second.id);
        expectEnded(token);
    }

    // ---------------------------------------------------------------- forged tokens

    @Test
    void aTokenThisServerDidNotSignForThisPersonaIsNobody() throws Exception {
        String token = personaToken(SandboxPersona.MEMBER_1);
        String[] parts = token.split("\\.");
        String[] others = personaToken(SandboxPersona.TRAINER).split("\\.");
        Claims claims = Jwts.claims(json.readValue(
            Base64.getUrlDecoder().decode(parts[1]), new TypeReference<Map<String, Object>>() { }));
        String ownersUid = decode(parts[1]).replace(first.id, owner.id);

        var before = allRows();
        for (String forged : List.of(
            Jwts.builder().setClaims(claims).signWith(key(), SignatureAlgorithm.HS512).compact(),
            Jwts.builder().setClaims(claims).setSubject(users.findById(first.id).orElseThrow().getEmail())
                .signWith(key(), SignatureAlgorithm.HS512).compact(),
            Jwts.builder().setClaims(claims).compact(),
            parts[0] + "." + others[1] + "." + parts[2],
            parts[0] + "." + encode(ownersUid) + "." + parts[2],
            parts[0] + "." + parts[1] + ".", parts[0] + "." + parts[1], token + "x", "", "a.b.c")) {
            var response = withToken(forged, put(PROFILE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"nickname\":\"forged\"}")).andReturn().getResponse();
            assertThat(response.getStatus()).as(forged).isEqualTo(401);
            assertThat(response.getHeader(SandboxFilter.HEADER)).isNull();
            withToken(forged, get(SANDBOX)).andExpect(status().isUnauthorized());
        }
        assertThat(allRows()).isEqualTo(before);
        assertThat(tokens.validateToken(token)).as("An ordinary login never accepts it").isFalse();
    }

    // ---------------------------------------------------------------- helpers

    /** An ended token is nobody, on every route: open to a persona, closed to it, or public. */
    private void expectEnded(String token) throws Exception {
        for (var call : List.of(get(PROFILE), get("/api/v1/ai/readiness"), get(SANDBOX), get("/api/health"),
            post(SESSION + "logout"), delete(PROFILE))) {
            withToken(token, call).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("SANDBOX_TOKEN_INVALID"))
                .andExpect(jsonPath("$.status").value(401)).andExpect(header().doesNotExist(SandboxFilter.HEADER));
        }
    }

    private ResultActions enter(String bearer, String persona) throws Exception {
        return withToken(bearer, post(ENTER).contentType(MediaType.APPLICATION_JSON)
            .content("{\"persona\":\"" + persona + "\"}"));
    }

    private String token(String bearer, String persona) throws Exception {
        return body(enter(bearer, persona).andExpect(status().isOk())).required("accessToken").asText();
    }

    /** What the server keeps right after a social login. */
    private String login() {
        var social = socialAccounts.findByProviderAndProviderId("kakao", H2_SUBJECT).orElseThrow();
        var principal = new PrincipalDetails(users.findById(owner.id).orElseThrow(), null, social.getId());
        return tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()), null);
    }

    private Session exchange(String login) throws Exception {
        return session(withToken(loginProofs.issue(login), post(SESSION + "exchange").header(HttpHeaders.ORIGIN, ORIGIN))
            .andExpect(status().isOk()).andReturn().getResponse());
    }

    private Session refresh(String cookie) throws Exception {
        return session(mvc.perform(post(SESSION + "refresh").header(HttpHeaders.ORIGIN, ORIGIN)
            .cookie(new Cookie(COOKIE, cookie))).andExpect(status().isOk()).andReturn().getResponse());
    }

    private Session session(MockHttpServletResponse response) throws Exception {
        String setCookie = response.getHeader(HttpHeaders.SET_COOKIE);
        return new Session(json.readTree(response.getContentAsByteArray()).required("accessToken").asText(),
            setCookie.substring(COOKIE.length() + 1, setCookie.indexOf(';')));
    }

    /** Accounts, logins and sessions: what a request to a closed route could have damaged. */
    private String accountRows() {
        return List.of("user_profiles", "social_accounts", "login_sessions", "signup_agreements").stream()
            .map(table -> jdbc.queryForList("SELECT * FROM " + table).toString()).toList().toString();
    }

    private void clearRowsOf(Persona persona) {
        jdbc.update("DELETE FROM trainer_memberships WHERE member_id = ?", persona.id);
        jdbc.update("DELETE FROM trainer_links WHERE member_id = ?", persona.id);
        jdbc.update("DELETE FROM trainer_privacy_consents WHERE user_id = ?", persona.id);
    }

    private Key key() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    private Claims claims(String token) {
        return Jwts.parserBuilder().setSigningKey(key()).build().parseClaimsJws(token).getBody();
    }

    private static String decode(String part) {
        return new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
    }

    private static String encode(String part) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(part.getBytes(StandardCharsets.UTF_8));
    }
}
