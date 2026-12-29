package com.fitcore.api.domain.trainer.operations;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;

/** 운영 지표의 SQL. 조회만 있고 건수와 시각만 돌려준다. 계정 ID 는 정원을 셀 트레이너를 고를 때만 읽고 밖으로 내보내지 않는다. */
@Component
@RequiredArgsConstructor
class OperationsStore {
    /** operations_evidence.kind */
    enum Kind {
        BACKUP, RESTORE_DRILL
    }

    record Run(boolean succeeded, Instant startedAt, Instant finishedAt) {
    }

    /** @param oldest 기한을 넘긴 예약 중 가장 오래된 것의 시각. 없으면 null */
    record Settlement(int overdue, Instant oldest, int unknown) {
    }

    private final JdbcTemplate jdbc;

    /** @param day KST 날짜 */
    int globalAiCalls(LocalDate day) {
        return jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits"
            + " WHERE bucket_key = 'GLOBAL' AND usage_date = ?", Integer.class, day).stream().findFirst().orElse(0);
    }

    Settlement settlement(Instant overdueBefore) {
        LocalDateTime before = utc(overdueBefore);
        return jdbc.queryForObject("SELECT COUNT(CASE WHEN status = 'HELD' AND created_at < ? THEN 1 END) AS overdue,"
                + " MIN(CASE WHEN status = 'HELD' AND created_at < ? THEN created_at END) AS oldest,"
                + " COUNT(CASE WHEN status = 'UNKNOWN' THEN 1 END) AS unknown_result"
                + " FROM ai_budget_reservations WHERE status IN ('HELD', 'UNKNOWN')",
            (rs, row) -> new Settlement(rs.getInt("overdue"), instant(rs, "oldest"), rs.getInt("unknown_result")),
            before, before);
    }

    /** @param notAfter 이보다 뒤에 끝났다는 기록은 시계가 틀린 것이므로 보지 않는다. 그대로 쓰면 언제까지나 최근 기록이 된다. */
    Optional<Run> lastRun(Kind kind, Instant notAfter) {
        return latest(kind, notAfter, "");
    }

    Optional<Run> lastSuccess(Kind kind, Instant notAfter) {
        return latest(kind, notAfter, " AND succeeded = 1");
    }

    private Optional<Run> latest(Kind kind, Instant notAfter, String condition) {
        return jdbc.query("SELECT succeeded, started_at, finished_at FROM operations_evidence"
                + " WHERE kind = ? AND finished_at <= ?" + condition
                + " ORDER BY finished_at DESC, evidence_id DESC LIMIT 1",
            (rs, row) -> new Run(rs.getBoolean("succeeded"), instant(rs, "started_at"), instant(rs, "finished_at")),
            kind.name(), utc(notAfter)).stream().findFirst();
    }

    /** 소유자 샌드박스의 합성 트레이너는 뺀다. */
    List<String> activeTrainerIds() {
        return jdbc.queryForList("SELECT user_id FROM user_profiles WHERE account_role = 'TRAINER'"
            + " AND status = 'ACTIVE' AND is_deleted = 0 AND sandbox_owner_id IS NULL", String.class);
    }

    /** 유효한지는 보지 않는다. 고유키는 닫지 않은 행이면 모두 거절한다. */
    int membersWithMultipleLinks() {
        return count("SELECT COUNT(*) FROM (SELECT member_id FROM trainer_links WHERE active_marker = 1"
            + " GROUP BY member_id HAVING COUNT(*) > 1) duplicated");
    }

    /** 안내문 버전만 아니면 지금도 유효했을 SERVICE 동의. */
    int outdatedServiceConsents() {
        return count("SELECT COUNT(*) FROM trainer_privacy_consents c JOIN user_profiles u ON u.user_id = c.user_id"
            + " WHERE c.purpose = 'SERVICE' AND c.granted = 1 AND c.notice_version <> ?"
            + " AND c.access_epoch = u.access_epoch AND u.account_role = 'MEMBER' AND u.status = 'ACTIVE'"
            + " AND u.is_deleted = 0 AND u.sandbox_owner_id IS NULL", ConsentPurpose.SERVICE.version());
    }

    /** 이 시각 뒤의 계정 관리 이력. 기록이 없는 종류는 나오지 않는다. */
    Map<String, Integer> accountAudits(Instant since) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.query("SELECT audit_action, COUNT(*) AS found FROM account_audit_logs WHERE created_at >= ?"
                + " GROUP BY audit_action ORDER BY audit_action",
            row -> {
                counts.put(row.getString("audit_action"), row.getInt("found"));
            }, utc(since));
        return counts;
    }

    /** 샌드박스를 만들거나 초기화할 때 남는 이력은 뺀다. 지워진 트레이너의 이력은 trainer_id 가 비어 있어도 센다. */
    int capacityAudits(Instant since) {
        return count("SELECT COUNT(*) FROM trainer_capacity_audit a LEFT JOIN user_profiles t ON t.user_id = a.trainer_id"
            + " WHERE a.created_at >= ? AND t.sandbox_owner_id IS NULL", utc(since));
    }

    private int count(String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
