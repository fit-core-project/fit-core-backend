package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxFilter;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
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
        first = new Persona(SandboxPersona.MEMBER_1);
        second = new Persona(SandboxPersona.MEMBER_2);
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
            return withHeader(owner, key.name(), request);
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

    ResultActions reset() throws Exception {
        return owner.call(post(SANDBOX + "/reset").contentType(MediaType.APPLICATION_JSON)
            .content("{\"confirmed\":true}"));
    }

    List<String> personaIds() {
        return List.of(coach.id, first.id, second.id);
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
