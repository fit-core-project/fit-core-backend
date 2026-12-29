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

/** 이미 정원이 있는 트레이너가 둘 있는 DB 에 V37 을 적용한다. */
class CoachFixtureMigrationTest {
    private static final String INSERT = "INSERT INTO trainer_sandbox_coach_fixture"
        + " (trainer_id, fixture_version, base_date, created_at) VALUES (?, ?, ?, ?)";
    private static final String TODAY = "2026-12-29";
    private static final String NOW = "2026-12-29 00:00:00";

    /** H2 의 CHECK 는 그것을 만든 연결이 닫히면 쓸 수 없다. 앱처럼 풀을 쓴다. */
    private final HikariDataSource database = new HikariDataSource();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);

    @BeforeEach
    void migrateAnExistingDatabase() {
        database.setJdbcUrl("jdbc:h2:mem:coach-fixture-" + UUID.randomUUID() + ";MODE=MySQL");
        database.setUsername("sa");
        database.setPassword("");
        migrate("35");
        for (String userId : List.of("trainer", "other", "unlimited")) {
            jdbc.update("INSERT INTO user_profiles (user_id, email, account_role) VALUES (?, ?, 'TRAINER')", userId,
                userId + "@fitcore.test");
        }
        for (String userId : List.of("trainer", "other")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 10, ?)",
                userId, NOW);
        }
        List<Map<String, Object>> capacities = capacities();
        migrate("37");
        assertThat(capacities()).isEqualTo(capacities);
        assertThat(marked()).as("No existing sandbox counts as seeded").isEmpty();
    }

    @AfterEach
    void close() {
        database.close();
    }

    @Test
    void aMarkerIsCompleteAndUniqueAndNeedsACapacity() {
        for (Object[] refused : new Object[][] {{"missing", "v", TODAY, NOW}, {"unlimited", "v", TODAY, NOW},
            {null, "v", TODAY, NOW}, {"trainer", null, TODAY, NOW}, {"trainer", "v", null, NOW},
            {"trainer", "v", TODAY, null}, {"trainer", "v".repeat(33), TODAY, NOW}}) {
            assertThatThrownBy(() -> jdbc.update(INSERT, refused)).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThat(jdbc.update(INSERT, "trainer", "coach-1", TODAY, NOW)).isOne();
        assertThatThrownBy(() -> jdbc.update(INSERT, "trainer", "coach-2", TODAY, NOW))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(marked()).containsExactly("trainer");
    }

    @Test
    void aMarkerEndsWithItsOwnCapacityOrAccountOnly() {
        for (String userId : List.of("trainer", "other")) {
            jdbc.update(INSERT, userId, "coach-1", TODAY, NOW);
        }
        jdbc.update("UPDATE trainer_member_capacities SET max_members = 20 WHERE trainer_id = 'trainer'");
        assertThat(marked()).containsExactly("other", "trainer");
        // 초기화가 지우는 행
        jdbc.update("DELETE FROM trainer_member_capacities WHERE trainer_id = 'trainer'");
        assertThat(marked()).containsExactly("other");
        // 탈퇴 정리가 지우는 행
        jdbc.update("DELETE FROM user_profiles WHERE user_id = 'other'");
        assertThat(marked()).isEmpty();
    }

    private List<String> marked() {
        return jdbc.queryForList("SELECT trainer_id FROM trainer_sandbox_coach_fixture ORDER BY trainer_id", String.class);
    }

    private List<Map<String, Object>> capacities() {
        return jdbc.queryForList("SELECT * FROM trainer_member_capacities ORDER BY trainer_id");
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(database).locations("classpath:db/migration").target(version).load().migrate();
    }
}
