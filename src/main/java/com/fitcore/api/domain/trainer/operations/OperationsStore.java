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

/**
 * 운영 지표의 SQL. 조회만 있고 건수와 시각만 돌려준다. 계정 ID 는 DB 안에서만 쓰고 읽어 오지 않는다. 트레이너를 겸하는 소유자를
 * TrainerAccess 에 물을 때 쓰는 {@link #otherTrainerCandidates()} 만 예외이고, 그 값도 지표에는 나가지 않는다.
 */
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

    /** 실제 트레이너 전체의 합계. atCapacity 는 빈자리가 없는 트레이너, withoutCapacity 는 정원을 정하지 않은 트레이너다. */
    record Seats(int trainers, int activeMemberships, int atCapacity, int withoutCapacity) {
    }

    /**
     * 트레이너별 활성 회원 수. 조건은 정원을 세는 MembershipStore.APPROVED 와 같아야 한다. 그쪽은 트레이너 한 명씩만 셀 수 있어
     * 여기에 옮겨 적었으므로, 그 기준을 바꾸면 여기와 OperationsApiTest 의 비교도 함께 바꾼다. 첫 번째 값은 트레이너를 겸하는
     * 소유자이고, 없으면 null 이라 아무도 더해지지 않는다.
     */
    private static final String ACTIVE_MEMBERS = "SELECT m.trainer_id, COUNT(DISTINCT m.member_id) AS active_members"
        + " FROM trainer_memberships m JOIN user_profiles t ON t.user_id = m.trainer_id"
        + " JOIN user_profiles u ON u.user_id = m.member_id JOIN trainer_links l ON l.link_id = m.link_id"
        + " WHERE m.status = 'ACTIVE'"
        + " AND t.is_deleted = 0 AND t.status = 'ACTIVE' AND (t.account_role = 'TRAINER' OR t.user_id = ?)"
        + " AND t.access_epoch = m.trainer_epoch"
        + " AND u.is_deleted = 0 AND u.status = 'ACTIVE' AND u.account_role = 'MEMBER' AND u.access_epoch = m.member_epoch"
        + " AND t.sandbox_owner_id IS NULL AND u.sandbox_owner_id IS NULL"
        + " AND EXISTS (SELECT 1 FROM trainer_privacy_consents pc WHERE pc.user_id = m.member_id"
        + " AND pc.purpose = 'SERVICE' AND pc.granted = 1 AND pc.access_epoch = m.member_epoch AND pc.notice_version = ?)"
        + " AND l.trainer_id = m.trainer_id AND l.member_id = m.member_id AND l.active_marker = 1 AND l.revoked_at IS NULL"
        + " AND l.trainer_epoch = m.trainer_epoch AND l.member_epoch = m.member_epoch AND l.paused_at IS NULL"
        + " GROUP BY m.trainer_id";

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

    /**
     * TRAINER 가 아닌데 정원이나 지금 epoch 의 승인된 회원이 있는 실제 계정. 정말 트레이너인지는 TrainerAccess 가 정한다. 트레이너
     * 기능을 쓴 적이 없는 소유자는 여기에 없으므로 트레이너 수에도 들어가지 않는다.
     */
    List<String> otherTrainerCandidates() {
        return jdbc.queryForList("SELECT p.user_id FROM user_profiles p WHERE p.account_role <> 'TRAINER'"
            + " AND p.status = 'ACTIVE' AND p.is_deleted = 0 AND p.sandbox_owner_id IS NULL"
            + " AND (EXISTS (SELECT 1 FROM trainer_member_capacities c WHERE c.trainer_id = p.user_id)"
            + " OR EXISTS (SELECT 1 FROM trainer_memberships m WHERE m.trainer_id = p.user_id"
            + " AND m.status = 'ACTIVE' AND m.trainer_epoch = p.access_epoch))", String.class);
    }

    /**
     * 트레이너 수와 관계없이 한 번에 센다. 소유자 샌드박스의 합성 트레이너는 뺀다.
     *
     * @param ownerTrainerId 트레이너를 겸하는 소유자. 없으면 null
     */
    Seats seats(String ownerTrainerId) {
        return jdbc.queryForObject("SELECT COUNT(*) AS trainers, COALESCE(SUM(a.active_members), 0) AS memberships,"
                + " COUNT(CASE WHEN c.max_members <= COALESCE(a.active_members, 0) THEN 1 END) AS at_capacity,"
                + " COUNT(CASE WHEN c.max_members IS NULL THEN 1 END) AS without_capacity"
                + " FROM user_profiles p LEFT JOIN trainer_member_capacities c ON c.trainer_id = p.user_id"
                + " LEFT JOIN (" + ACTIVE_MEMBERS + ") a ON a.trainer_id = p.user_id"
                + " WHERE (p.account_role = 'TRAINER' OR p.user_id = ?) AND p.status = 'ACTIVE' AND p.is_deleted = 0"
                + " AND p.sandbox_owner_id IS NULL",
            (rs, row) -> new Seats(rs.getInt("trainers"), rs.getInt("memberships"), rs.getInt("at_capacity"),
                rs.getInt("without_capacity")),
            ownerTrainerId, ConsentPurpose.SERVICE.version(), ownerTrainerId);
    }

    /** 중지한 연결은 active_marker 가 1 이어도 세지 않는다. 계정이나 동의가 유효한지는 보지 않는다. */
    int membersWithMultipleLinks() {
        return count("SELECT COUNT(*) FROM (SELECT member_id FROM trainer_links WHERE active_marker = 1"
            + " AND paused_at IS NULL GROUP BY member_id HAVING COUNT(*) > 1) duplicated");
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
