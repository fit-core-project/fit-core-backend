package com.fitcore.api.domain.trainer.inquiry;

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

/** 이미 연결과 공유 동의가 있는 DB 에 V35 를 적용한다. */
class CoachMetricGrantMigrationTest {
    private static final String INSERT = "INSERT INTO trainer_coach_metric_grants (link_id, revision, body_trend,"
        + " nutrition_targets, notice_version, sensitive_epoch, granted_at, expires_at)"
        + " VALUES (?, 'r', ?, ?, 'v', 1, ?, ?)";

    /** H2 의 CHECK 는 그것을 만든 연결이 닫히면 쓸 수 없다. 앱처럼 풀을 쓴다. */
    private final HikariDataSource database = new HikariDataSource();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);

    @BeforeEach
    void open() {
        database.setJdbcUrl("jdbc:h2:mem:grants-" + UUID.randomUUID() + ";MODE=MySQL");
        database.setUsername("sa");
        database.setPassword("");
    }

    @AfterEach
    void close() {
        database.close();
    }

    @Test
    void existingLinksAndSharesGetNoGrantAndAreLeftAsTheyWere() {
        seedBeforeV35();
        Map<String, List<Map<String, Object>>> before = existing();

        migrate("35");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coach_metric_grants", Integer.class)).isZero();
        assertThat(existing()).isEqualTo(before);
    }

    @Test
    void aGrantNeedsAnExistingLinkAtLeastOneItemAndAPeriodAndEndsWithTheLink() {
        seedBeforeV35();
        migrate("35");
        String from = "2026-12-29 00:00:00";
        String to = "2027-01-28 00:00:00";

        for (Object[] refused : new Object[][] {{"missing", 1, 1, from, to}, {"link", 0, 0, from, to},
            {"link", 1, 0, from, from}, {"link", 1, 0, to, from}, {"link", null, 1, from, to}, {"link", 1, null, from, to},
            {"link", 1, 0, from, null}}) {
            assertThatThrownBy(() -> jdbc.update(INSERT, refused)).isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThat(jdbc.update(INSERT, "link", 1, 0, from, to)).isOne();
        assertThatThrownBy(() -> jdbc.update(INSERT, "link", 0, 1, from, to))
            .isInstanceOf(DataIntegrityViolationException.class);

        jdbc.update("DELETE FROM user_profiles WHERE user_id = 'member'");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coach_metric_grants", Integer.class)).isZero();
    }

    private void seedBeforeV35() {
        migrate("34");
        for (String userId : List.of("trainer", "member")) {
            jdbc.update("INSERT INTO user_profiles (user_id, email, account_role) VALUES (?, ?, ?)", userId,
                userId + "@fitcore.test", userId.toUpperCase());
        }
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
            + " VALUES ('link', 'trainer', 'member', 0, 0, '2026-12-01 00:00:00')");
        jdbc.update("INSERT INTO trainer_share_consents (consent_id, link_id, active_link_id, member_id, trainer_id,"
            + " member_epoch, trainer_epoch, sensitive_epoch, notice_version, granted_at)"
            + " VALUES ('consent', 'link', 'link', 'member', 'trainer', 0, 0, 1, 'trainer-share-v2', '2026-12-01 00:00:00')");
    }

    private Map<String, List<Map<String, Object>>> existing() {
        return Map.of("links", jdbc.queryForList("SELECT * FROM trainer_links"),
            "consents", jdbc.queryForList("SELECT * FROM trainer_share_consents"));
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(database).locations("classpath:db/migration").target(version).load().migrate();
    }
}
