package com.fitcore.api.domain.trainer.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fitcore.api.domain.trainer.operations.OperationsStore.Kind;
import com.fitcore.api.domain.trainer.operations.OperationsStore.Run;
import com.zaxxer.hikari.HikariDataSource;

/** 이미 쓰던 DB 에 V51 을 적용하고 기록의 규칙을 확인한다. 모든 값은 합성이다. */
class OperationsEvidenceMigrationTest {
    private static final String START = "2026-12-29 01:00:00";
    private static final String END = "2026-12-29 01:21:00";
    private static final String SHA = "ab".repeat(32);

    /** H2 의 CHECK 는 그것을 만든 연결이 닫히면 쓸 수 없다. 앱처럼 풀을 쓴다. */
    private final HikariDataSource database = new HikariDataSource();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);
    private final OperationsStore store = new OperationsStore(jdbc);

    @BeforeEach
    void migrateAnExistingDatabase() {
        database.setJdbcUrl("jdbc:h2:mem:operations-" + UUID.randomUUID() + ";MODE=MySQL");
        database.setUsername("sa");
        database.setPassword("");
        migrate("37");
        for (String userId : List.of("one", "two", "member", "single")) {
            jdbc.update("INSERT INTO user_profiles (user_id, email) VALUES (?, ?)", userId, userId + "@fitcore.test");
        }
    }

    @AfterEach
    void close() {
        database.close();
    }

    @Test
    void aSuccessNeedsProofAndAFailureDoesNot() {
        migrate("51");
        Object[][] refused = {
            {null, "BACKUP", 1, START, END, SHA, 1L, null, null},
            {id(), "OTHER", 1, START, END, SHA, 1L, null, null},
            {id(), null, 0, START, END, null, null, null, null},
            {id(), "BACKUP", 2, START, END, SHA, 1L, null, null},
            {id(), "BACKUP", null, START, END, SHA, 1L, null, null},
            {id(), "BACKUP", 1, END, START, SHA, 1L, null, null},
            {id(), "BACKUP", 0, START, null, null, null, null, null},
            {id(), "BACKUP", 1, START, END, null, 1L, null, null},
            {id(), "BACKUP", 1, START, END, SHA, null, null, null},
            {id(), "BACKUP", 1, START, END, SHA, 0L, null, null},
            {id(), "RESTORE_DRILL", 1, START, END, SHA, 1L, null, null},
            {id(), "RESTORE_DRILL", 1, START, END, SHA, 1L, 0, 0},
            {id(), "RESTORE_DRILL", 1, START, END, SHA, 1L, 60, null},
            {id(), "RESTORE_DRILL", 1, START, END, SHA, 1L, 60, 1},
        };
        for (Object[] row : refused) {
            assertThatThrownBy(() -> insert(row)).as(Arrays.toString(row))
                .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operations_evidence", Integer.class)).isZero();

        insert(id(), "BACKUP", 1, START, END, SHA, 1L, null, null);
        insert(id(), "BACKUP", 0, START, START, null, null, null, null);
        insert(id(), "RESTORE_DRILL", 1, START, END, SHA, 1L, 60, 0);
        insert(id(), "RESTORE_DRILL", 0, START, END, SHA, 1L, 60, 1);
    }

    @Test
    void oneRunIsRecordedOnce() {
        migrate("51");
        String run = id();
        insert(run, "BACKUP", 0, START, END, null, null, null, null);
        assertThatThrownBy(() -> insert(run, "BACKUP", 1, START, END, SHA, 1L, null, null))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** 늦게 넣은 예전 기록이나 시계가 틀린 기록이 최근 실행을 가리지 않는다. */
    @Test
    void theLatestRunIsChosenByWhenItFinished() {
        migrate("51");
        Instant notAfter = Instant.parse("2026-12-29T03:05:00Z");
        assertThat(store.lastRun(Kind.BACKUP, notAfter)).isEmpty();
        insert(id(), "BACKUP", 0, "2026-12-29 02:00:00", "2026-12-29 02:01:00", null, null, null, null);
        insert(id(), "BACKUP", 1, START, END, SHA, 1L, null, null);
        insert(id(), "BACKUP", 1, "2026-12-27 01:00:00", "2026-12-27 01:01:00", SHA, 1L, null, null);
        insert(id(), "BACKUP", 1, START, "2027-12-29 01:00:00", SHA, 1L, null, null);

        assertThat(store.lastRun(Kind.BACKUP, notAfter)).contains(new Run(false,
            Instant.parse("2026-12-29T02:00:00Z"), Instant.parse("2026-12-29T02:01:00Z")));
        assertThat(store.lastSuccess(Kind.BACKUP, notAfter)).contains(new Run(true,
            Instant.parse("2026-12-29T01:00:00Z"), Instant.parse("2026-12-29T01:21:00Z")));
        assertThat(store.lastRun(Kind.RESTORE_DRILL, notAfter)).isEmpty();
    }

    /** V38 전부터 트레이너가 둘인 회원. 중지한 연결은 active_marker 가 1 로 남아도 중복으로 세지 않는다. */
    @Test
    void membersWithSeveralLinksAreCountedOnceAndPausedLinksAreNot() {
        link("one", "member", 1);
        link("two", "member", 1);
        link("one", "single", 1);
        link("two", "single", null);
        migrate("51");
        assertThat(store.membersWithMultipleLinks()).isOne();

        jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE trainer_id = 'two' AND member_id = 'member'", END);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE member_id = 'member'"
            + " AND active_marker = 1", Integer.class)).isEqualTo(2);
        assertThat(store.membersWithMultipleLinks()).isZero();

        jdbc.update("UPDATE trainer_links SET paused_at = NULL");
        assertThat(store.membersWithMultipleLinks()).isOne();
    }

    private void link(String trainerId, String memberId, Integer activeMarker) {
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch,"
            + " active_marker, created_at) VALUES (?, ?, ?, 0, 0, ?, ?)", id(), trainerId, memberId, activeMarker, START);
    }

    private void insert(Object... row) {
        jdbc.update("INSERT INTO operations_evidence (run_id, kind, succeeded, started_at, finished_at, archive_sha256,"
            + " archive_bytes, tables_checked, tables_mismatched) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", row);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(database).locations("classpath:db/migration").target(version).load().migrate();
    }
}
