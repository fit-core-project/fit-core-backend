package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxFilter;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Every test gets a new owner, and so a new sandbox. A persona has no login of its own: the owner's header selects it. */
abstract class SandboxJourneySupport extends TrainerApprovalSupport {
    static final String SANDBOX = "/api/v1/admin/sandbox";
    static final String PROFILE = "/api/profile/me";
    static final String DIET_LOGS = "/api/diet-logs";

    @Autowired JdbcTemplate jdbc;

    Persona coach;
    Persona first;
    Persona second;
    /** All ten, in order. first and second are the two that most journeys use. */
    List<Persona> members;

    @Override
    Actor registerOperator() {
        jdbc.update("UPDATE user_profiles SET email = CONCAT('former+', user_id) WHERE email = ?",
            H2_SUBJECT + "@fitcore.test");
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", H2_SUBJECT);
        return super.registerOperator();
    }

    /** Runs after the owner exists: superclass set-up comes first. */
    @BeforeEach
    void createSandbox() throws Exception {
        owner.call(post(SANDBOX)).andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));
        coach = new Persona(SandboxPersona.TRAINER);
        members = Arrays.stream(SandboxPersona.values()).filter(key -> key != SandboxPersona.TRAINER)
            .map(Persona::new).toList();
        first = members.get(0);
        second = members.get(1);
    }

    /** The trainer, then the ten members. */
    List<Persona> personas() {
        return Stream.concat(Stream.of(coach), members.stream()).toList();
    }

    /**
     * Turns the owner's sandbox back into an incomplete one, for example the three accounts of an earlier release. Only
     * accounts without records of their own can go.
     */
    void removePersonas(Collection<SandboxPersona> keys) {
        for (SandboxPersona key : keys) {
            String id = account(owner, key).getUserId();
            for (String table : List.of("trainer_memberships", "trainer_links")) {
                jdbc.update("DELETE FROM " + table + " WHERE trainer_id = ? OR member_id = ?", id, id);
            }
            for (String table : List.of("trainer_privacy_consents", "trainer_privacy_consent_audit", "user_profiles")) {
                jdbc.update("DELETE FROM " + table + " WHERE user_id = ?", id);
            }
        }
    }

    /** Tokens from POST /enter, for the tests that switch account instead of sending the header. */
    private final Map<SandboxPersona, String> entered = new ConcurrentHashMap<>();

    /** Overridden to replay the same journeys with a persona's own token and no header. */
    boolean switchesAccount() {
        return false;
    }

    ResultActions enter(Actor actor, String persona) throws Exception {
        return actor.call(post(SANDBOX + "/enter").contentType(MediaType.APPLICATION_JSON)
            .content("{\"persona\":\"" + persona + "\"}"));
    }

    /** Enters as the owner and returns the persona's token. */
    String personaToken(SandboxPersona key) throws Exception {
        return body(enter(owner, key.name()).andExpect(status().isOk())).required("accessToken").asText();
    }

    ResultActions withToken(String token, AbstractMockHttpServletRequestBuilder<?> request) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .accept(MediaType.APPLICATION_JSON));
    }

    /** One token for the whole test, as a screen would use it. */
    private ResultActions switched(SandboxPersona key, AbstractMockHttpServletRequestBuilder<?> request) throws Exception {
        String token = entered.get(key);
        if (token == null) {
            token = personaToken(key);
            entered.put(key, token);
        }
        return withToken(token, request);
    }

    /** Calls as the owner with the header, so every inherited journey helper also works for a persona. */
    final class Persona extends Actor {
        final SandboxPersona key;

        Persona(SandboxPersona key) {
            super(account(owner, key), null);
            this.key = key;
        }

        @Override
        ResultActions call(AbstractMockHttpServletRequestBuilder<?> request) throws Exception {
            return switchesAccount() ? switched(key, request) : withHeader(owner, key.name(), request);
        }

        /** What a leaked or forged login of the synthetic account itself would do. */
        ResultActions callWithOwnToken(AbstractMockHttpServletRequestBuilder<?> request) throws Exception {
            return super.call(request);
        }
    }

    UserProfileEntity account(Actor sandboxOwner, SandboxPersona key) {
        return users.findBySandboxOwnerIdAndSandboxPersona(sandboxOwner.id, key).orElseThrow();
    }

    static ResultActions withHeader(Actor actor, String value, AbstractMockHttpServletRequestBuilder<?> request)
        throws Exception {
        return actor.call(request.header(SandboxFilter.HEADER, value));
    }

    /** A reset ends every token, so the next call of a persona enters again. */
    ResultActions reset() throws Exception {
        entered.clear();
        return owner.call(post(SANDBOX + "/reset").contentType(MediaType.APPLICATION_JSON)
            .content("{\"confirmed\":true}"));
    }

    List<String> personaIds() {
        return personas().stream().map(persona -> persona.id).toList();
    }

    String onlyLink(Persona member) {
        return jdbc.queryForObject("SELECT link_id FROM trainer_links WHERE trainer_id = ? AND member_id = ?"
            + " AND active_marker = 1", String.class, coach.id, member.id);
    }

    /** Every row of every table, split by whether it names one of these accounts. */
    Map<String, List<String>> rows(Collection<String> accounts, boolean naming) {
        Map<String, List<String>> rows = new TreeMap<>();
        for (String table : tables()) {
            rows.put(table, jdbc.query("SELECT * FROM \"" + table + "\"", (rs, row) -> {
                List<String> values = new ArrayList<>();
                for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                    values.add(rs.getString(column));
                }
                return values.toString();
            }).stream().filter(row -> accounts.stream().anyMatch(row::contains) == naming).sorted().toList());
        }
        assertThat(rows.values()).as("The snapshot must see data").anyMatch(found -> !found.isEmpty());
        return rows;
    }

    Map<String, List<String>> allRows() {
        return rows(List.of(), false);
    }

    private List<String> tables() {
        return jdbc.queryForList("SELECT table_name FROM information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' AND table_type = 'BASE TABLE' ORDER BY table_name", String.class);
    }
}
