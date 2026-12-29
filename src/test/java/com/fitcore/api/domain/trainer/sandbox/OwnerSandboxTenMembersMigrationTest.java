package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariDataSource;

/** 회원이 둘인 샌드박스와 실제 계정이 있는 DB 에 V36 을 적용한다. */
class OwnerSandboxTenMembersMigrationTest {
    private static final String INSERT = "INSERT INTO user_profiles (user_id, email, account_role, sandbox_owner_id,"
        + " sandbox_persona) VALUES (?, ?, ?, ?, ?)";

    /** H2 의 CHECK 는 그것을 만든 연결이 닫히면 쓸 수 없다. 앱처럼 풀을 쓴다. */
    private final HikariDataSource database = new HikariDataSource();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);

    @BeforeEach
    void seedBeforeV36() {
        database.setJdbcUrl("jdbc:h2:mem:ten-members-" + UUID.randomUUID() + ";MODE=MySQL");
        database.setUsername("sa");
        database.setPassword("");
        migrate("35");
        add("ADMIN", null, null);
        add("MEMBER", null, null);
        add("TRAINER", "owner", "TRAINER");
        add("MEMBER", "owner", "MEMBER_1");
        add("MEMBER", "owner", "MEMBER_2");
        expectRefused("MEMBER", "owner", "MEMBER_3");
    }

    @AfterEach
    void close() {
        database.close();
    }

    @Test
    void everyExistingAccountIsLeftAsItWasAndNoneIsAdded() {
        List<Map<String, Object>> before = accounts();
        migrate("36");
        assertThat(accounts()).isEqualTo(before).hasSize(5);
    }

    @Test
    void onlyTheTenMembersBecomePossibleAndEveryOtherRuleStays() {
        migrate("36");
        for (int member = 3; member <= 10; member++) {
            add("MEMBER", "owner", "MEMBER_" + member);
        }
        for (SandboxPersona persona : SandboxPersona.values()) {
            expectRefused(persona.getRole().name(), "owner", persona.name()); // 소유자마다 하나씩이다.
            add(persona.getRole().name(), "another", persona.name());
        }

        for (String unknown : List.of("MEMBER_0", "MEMBER_11", "MEMBER_", "MEMBER_100", "OWNER", "")) {
            expectRefused("MEMBER", "third", unknown);
        }
        expectRefused("TRAINER", "third", "MEMBER_10");
        expectRefused("ADMIN", "third", "MEMBER_10");
        expectRefused("MEMBER", "third", "TRAINER");
        expectRefused("ADMIN", "third", "TRAINER");
        expectRefused("MEMBER", "third", null);
        expectRefused("MEMBER", null, "MEMBER_10");
    }

    private void add(String role, String ownerId, String persona) {
        String id = UUID.randomUUID().toString();
        assertThat(jdbc.update(INSERT, id, id + "@fitcore.test", role, ownerId, persona)).isOne();
    }

    private void expectRefused(String role, String ownerId, String persona) {
        assertThatThrownBy(() -> add(role, ownerId, persona)).as("%s %s %s", role, ownerId, persona)
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    private List<Map<String, Object>> accounts() {
        return jdbc.queryForList("SELECT * FROM user_profiles ORDER BY user_id");
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(database).locations("classpath:db/migration").target(version).load().migrate();
    }
}
