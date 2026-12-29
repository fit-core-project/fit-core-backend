package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.zaxxer.hikari.HikariDataSource;

/** 연결이 이미 있는 DB 에 V38 을 적용한다. 트레이너가 둘인 회원이 있어도 실패하거나 무엇을 끝내지 않는다. */
class RelationshipMigrationTest {
    /** H2 의 CHECK 는 그것을 만든 연결이 닫히면 쓸 수 없다. 앱처럼 풀을 쓴다. */
    private final HikariDataSource database = new HikariDataSource();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);

    @BeforeEach
    void open() {
        database.setJdbcUrl("jdbc:h2:mem:relationships-" + UUID.randomUUID() + ";MODE=MySQL");
        database.setUsername("sa");
        database.setPassword("");
    }

    @AfterEach
    void close() {
        database.close();
    }

    @Test
    void everyExistingRowIsKeptIncludingAMemberWithTwoTrainers() {
        migrate("37");
        for (String userId : List.of("trainer1", "trainer2", "member")) {
            jdbc.update("INSERT INTO user_profiles (user_id, email, account_role) VALUES (?, ?, ?)", userId,
                userId + "@fitcore.test", userId.startsWith("trainer") ? "TRAINER" : "MEMBER");
        }
        String kept = ApprovedLinkFixture.earlierTrainer(jdbc, "trainer1", "member");
        ApprovedLinkFixture.earlierTrainer(jdbc, "trainer2", "member");
        String ended = ApprovedLinkFixture.earlierTrainer(jdbc, "trainer1", "trainer2");
        jdbc.update("UPDATE trainer_links SET active_marker = NULL, revoked_at = '2026-12-02 00:00:00' WHERE link_id = ?", ended);
        List<Map<String, Object>> links = rows("trainer_links", "link_id");
        List<Map<String, Object>> memberships = rows("trainer_memberships", "application_id");

        migrate("38");

        assertThat(rows("trainer_links", "link_id")).isEqualTo(with(links, "PAUSED_AT"));
        assertThat(rows("trainer_memberships", "application_id")).isEqualTo(with(memberships, "TRANSFER_LINK_ID"));

        // 소수 초 6자리까지 저장하고, 중지해도 열린 연결의 표시는 그대로다.
        jdbc.update("UPDATE trainer_links SET paused_at = '2026-12-29 01:02:03.123456' WHERE link_id = ?", kept);
        assertThat(jdbc.queryForObject("SELECT paused_at FROM trainer_links WHERE link_id = ? AND active_marker = 1",
            java.time.LocalDateTime.class, kept)).isEqualTo("2026-12-29T01:02:03.123456");
    }

    private static List<Map<String, Object>> with(List<Map<String, Object>> rows, String emptyColumn) {
        rows.forEach(row -> row.put(emptyColumn, null));
        return rows;
    }

    private List<Map<String, Object>> rows(String table, String key) {
        return jdbc.queryForList("SELECT * FROM " + table + " ORDER BY " + key);
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(database).locations("classpath:db/migration").target(version).load().migrate();
    }
}
