package com.fitcore.api.domain.trainer.privacy;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * 목적별 동의와 철회. 회원마다 SERVICE 행을 먼저 잠가 순서를 정하고, 잠근 뒤에는 잠금 조회로만 상태를 읽는다
 * (MariaDB REPEATABLE READ 의 일반 조회는 잠금을 기다리기 전의 값을 돌려줄 수 있다).
 */
@Service
public class PrivacyConsentService {

    /** 하루에 새로 동의할 수 있는 횟수. 철회는 동의한 만큼만 생기므로 따로 막지 않는다. */
    static final int DAILY_GRANT_LIMIT = 20;
    private static final int HISTORY_LIMIT = 50;

    private static final String SELECT_ROW =
        "SELECT granted, notice_version, generation, access_epoch, subject_key, granted_at, withdrawn_at"
            + " FROM trainer_privacy_consents WHERE user_id = ? AND purpose = ?";

    private static final RowMapper<Row> ROW = (rs, n) -> new Row(
        rs.getBoolean("granted"), rs.getString("notice_version"), rs.getLong("generation"),
        rs.getLong("access_epoch"), rs.getString("subject_key"),
        rs.getObject("granted_at", LocalDateTime.class), rs.getObject("withdrawn_at", LocalDateTime.class));

    private final JdbcTemplate jdbc;
    private final PrivacyAccessGate access;
    private final ApplicationEventPublisher events;
    private final boolean analyticsEnabled;

    PrivacyConsentService(JdbcTemplate jdbc, PrivacyAccessGate access, ApplicationEventPublisher events,
                          @Value("${fit.trainer.analytics-enabled:false}") boolean analyticsEnabled) {
        this.jdbc = jdbc;
        this.access = access;
        this.events = events;
        this.analyticsEnabled = analyticsEnabled;
    }

    /** 역할이 바뀐 사용자도 예전 동의를 보고 철회할 수 있도록 회원 권한을 요구하지 않는다. */
    @Transactional(readOnly = true)
    public ConsentOverview overview(String userId) {
        OptionalLong epoch = access.activeMemberEpoch(userId);
        List<ConsentOverview.State> consents = Arrays.stream(ConsentPurpose.values())
            .map(purpose -> state(purpose, find(SELECT_ROW, userId, purpose), epoch))
            .toList();
        List<ConsentOverview.History> history = jdbc.query(
            "SELECT purpose, action, reason, notice_version, occurred_at FROM trainer_privacy_consent_audit"
                + " WHERE user_id = ? ORDER BY audit_id DESC LIMIT " + HISTORY_LIMIT,
            (rs, n) -> new ConsentOverview.History(
                ConsentPurpose.valueOf(rs.getString("purpose")), rs.getString("action"), rs.getString("reason"),
                rs.getString("notice_version"), iso(rs.getObject("occurred_at", LocalDateTime.class))),
            userId);
        return new ConsentOverview(consents, history);
    }

    /** version 은 회원이 화면에서 본 안내문의 버전이다. 그 사이 안내문이 바뀌었으면 409. */
    @Transactional
    public void grant(String userId, ConsentPurpose purpose, String version) {
        access.requireMember(userId);
        long epoch = access.epoch(userId);
        if (purpose == ConsentPurpose.QUALITY && !analyticsEnabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!purpose.version().equals(version)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }

        createRowIfMissing(userId, ConsentPurpose.SERVICE);
        Row service = lock(userId, ConsentPurpose.SERVICE);
        if (purpose == ConsentPurpose.SENSITIVE && !effective(service, ConsentPurpose.SERVICE, epoch)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        createRowIfMissing(userId, purpose);
        Row row = lock(userId, purpose);
        if (effective(row, purpose, epoch)) {
            return;
        }

        LocalDateTime now = PrivacyPolicy.utcNow();
        Integer recentGrants = jdbc.queryForObject(
            "SELECT COUNT(*) FROM trainer_privacy_consent_audit"
                + " WHERE user_id = ? AND action = 'GRANTED' AND occurred_at > ?",
            Integer.class, userId, now.minusDays(1));
        if (recentGrants != null && recentGrants >= DAILY_GRANT_LIMIT) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }

        // 예전 안내문이나 예전 계정 상태에서 모은 기록은 새 동의로 넘기지 않는다.
        deleteCorrections(row.subjectKey());
        long generation = row.generation() + 1;
        jdbc.update(
            "UPDATE trainer_privacy_consents SET granted = 1, notice_version = ?, generation = ?, access_epoch = ?,"
                + " subject_key = ?, granted_at = ?, withdrawn_at = NULL WHERE user_id = ? AND purpose = ?",
            version, generation, epoch,
            purpose == ConsentPurpose.QUALITY ? UUID.randomUUID().toString() : null,
            now, userId, purpose.name());
        audit(userId, purpose, "GRANTED", "USER", version, generation, now);
    }

    /** 역할, 기능 설정, 횟수와 관계없이 항상 할 수 있다. 동의한 적이 없으면 아무 일도 하지 않는다. */
    @Transactional
    public void withdraw(String userId, ConsentPurpose purpose) {
        lock(userId, ConsentPurpose.SERVICE);
        withdrawLocked(userId, purpose, "USER");
        if (purpose == ConsentPurpose.SERVICE) {
            withdrawLocked(userId, ConsentPurpose.SENSITIVE, "SERVICE_WITHDRAWN");
        }
    }

    /** 탈퇴·정지 때 계정 모듈이 부른다. */
    @Transactional
    public void withdrawAll(String userId) {
        lock(userId, ConsentPurpose.SERVICE);
        for (ConsentPurpose purpose : ConsentPurpose.values()) {
            withdrawLocked(userId, purpose, "ACCOUNT");
        }
    }

    private void withdrawLocked(String userId, ConsentPurpose purpose, String reason) {
        Row row = lock(userId, purpose);
        if (row == null || !row.granted()) {
            return;
        }
        LocalDateTime now = PrivacyPolicy.utcNow();
        deleteCorrections(row.subjectKey());
        jdbc.update(
            "UPDATE trainer_privacy_consents SET granted = 0, subject_key = NULL, withdrawn_at = ?"
                + " WHERE user_id = ? AND purpose = ?",
            now, userId, purpose.name());
        audit(userId, purpose, "WITHDRAWN", reason, row.version(), row.generation(), now);
        events.publishEvent(new ConsentWithdrawnEvent(userId, purpose, row.generation()));
    }

    private void deleteCorrections(String subjectKey) {
        if (subjectKey != null) {
            jdbc.update("DELETE FROM trainer_privacy_corrections WHERE subject_key = ?", subjectKey);
        }
    }

    private void createRowIfMissing(String userId, ConsentPurpose purpose) {
        if (find(SELECT_ROW, userId, purpose) != null) {
            return;
        }
        try {
            jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version)"
                + " VALUES (?, ?, 0, '')", userId, purpose.name());
        } catch (DuplicateKeyException e) {
            // 동시에 들어온 첫 요청이 먼저 만들었다.
        }
    }

    private void audit(String userId, ConsentPurpose purpose, String action, String reason, String version,
                       long generation, LocalDateTime now) {
        jdbc.update("INSERT INTO trainer_privacy_consent_audit"
                + " (user_id, purpose, action, reason, notice_version, generation, occurred_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)",
            userId, purpose.name(), action, reason, version, generation, now);
    }

    private Row lock(String userId, ConsentPurpose purpose) {
        return find(SELECT_ROW + " FOR UPDATE", userId, purpose);
    }

    private Row find(String sql, String userId, ConsentPurpose purpose) {
        List<Row> rows = jdbc.query(sql, ROW, userId, purpose.name());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private ConsentOverview.State state(ConsentPurpose purpose, Row row, OptionalLong epoch) {
        boolean stored = row != null && row.granted();
        boolean effective = epoch.isPresent() && effective(row, purpose, epoch.getAsLong());
        return new ConsentOverview.State(
            purpose,
            effective,
            epoch.isPresent() && (purpose != ConsentPurpose.QUALITY || analyticsEnabled),
            stored && !effective,
            purpose.version(),
            stored ? iso(row.grantedAt()) : null,
            row == null ? null : iso(row.withdrawnAt()),
            purpose.notice());
    }

    private static boolean effective(Row row, ConsentPurpose purpose, long epoch) {
        return row != null && row.granted() && purpose.version().equals(row.version()) && row.accessEpoch() == epoch;
    }

    private static String iso(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC).toString();
    }

    private record Row(boolean granted, String version, long generation, long accessEpoch, String subjectKey,
                       LocalDateTime grantedAt, LocalDateTime withdrawnAt) {
    }
}
