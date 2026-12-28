package com.fitcore.api.domain.trainer.privacy;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * 목적별 동의와 철회. 회원마다 SERVICE 행을 먼저 잠가 순서를 정한다. MariaDB 의 기본 REPEATABLE READ 에서는
 * 잠금을 기다린 뒤에도 기다리기 전의 값을 읽을 수 있어, 동의는 READ COMMITTED 로 처리한다.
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
        boolean serviceEffective = epoch.isPresent() && effective(
            find(SELECT_ROW, userId, ConsentPurpose.SERVICE), ConsentPurpose.SERVICE, epoch.getAsLong());
        List<ConsentOverview.State> consents = Arrays.stream(ConsentPurpose.values())
            .map(purpose -> state(purpose, find(SELECT_ROW, userId, purpose), epoch, serviceEffective))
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

    /** 최초 동의나 재동의 전에 남은 과거 승인을 닫는다. 실제 철회가 아니므로 철회 감사 이력은 만들지 않는다. */
    public record ServiceConsentStarting(String userId) {
    }

    /**
     * 유효한 민감정보 동의가 없던 상태에서 새로 시작한다. 동의 행이 사라졌거나 예전 행으로 되돌아갔으면 새 세대가 예전
     * 공유의 세대와 겹칠 수 있으므로, 남은 공유를 먼저 닫는다.
     */
    public record SensitiveConsentStarting(String userId) {
    }

    /** version 은 회원이 화면에서 본 안내문의 버전이다. 그 사이 안내문이 바뀌었으면 409. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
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

        // 여기까지 왔으면 SERVICE 나 SENSITIVE 의 효력이 끊긴 적이 있다. 남아 있는 민감정보 동의를 끝내지 않으면
        // SERVICE 만 다시 동의해도 예전 공유가 되살아난다.
        if (purpose != ConsentPurpose.QUALITY) {
            withdrawLocked(userId, ConsentPurpose.SENSITIVE, "LAPSED");
            if (purpose == ConsentPurpose.SERVICE) {
                if (service.granted()) {
                    withdrawLocked(userId, ConsentPurpose.SERVICE, "LAPSED");
                } else {
                    events.publishEvent(new ServiceConsentStarting(userId));
                }
            } else {
                // 위의 철회는 이 행의 세대까지만 공유를 끝낸다. 행이 예전 세대로 돌아갔으면 더 뒤의 공유가 남는다.
                events.publishEvent(new SensitiveConsentStarting(userId));
            }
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

    /** 역할과 횟수에 관계없이 할 수 있다. 동의한 적이 없으면 아무 일도 하지 않는다. */
    @Transactional
    public void withdraw(String userId, ConsentPurpose purpose) {
        if (purpose == ConsentPurpose.SERVICE) {
            // Serialize with membership approval and consent grants before locking consent rows.
            jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", String.class, userId);
        }
        lock(userId, ConsentPurpose.SERVICE);
        withdrawLocked(userId, purpose, "USER");
        if (purpose == ConsentPurpose.SERVICE) {
            withdrawLocked(userId, ConsentPurpose.SENSITIVE, "SERVICE_WITHDRAWN");
        }
    }

    /** 회원용 동의가 없는 트레이너도 권한을 잃을 때 기존 연결을 끝내야 한다. */
    public record AccountAccessEnded(String userId) {
    }

    /** 탈퇴·정지 때 계정 모듈이 부른다. */
    @Transactional
    public void withdrawAll(String userId) {
        lock(userId, ConsentPurpose.SERVICE);
        for (ConsentPurpose purpose : ConsentPurpose.values()) {
            withdrawLocked(userId, purpose, "ACCOUNT");
        }
        events.publishEvent(new AccountAccessEnded(userId));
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

    /**
     * 이미 있으면 그대로 두고 배타 잠금만 얻는다. 일반 INSERT 의 중복 오류는 공유 잠금을 남겨, 첫 동의가 동시에
     * 여러 번 들어오면 이어지는 FOR UPDATE 끼리 교착된다.
     */
    private void createRowIfMissing(String userId, ConsentPurpose purpose) {
        jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version)"
            + " VALUES (?, ?, 0, '') ON DUPLICATE KEY UPDATE user_id = user_id", userId, purpose.name());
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

    private ConsentOverview.State state(ConsentPurpose purpose, Row row, OptionalLong epoch, boolean serviceEffective) {
        boolean stored = row != null && row.granted();
        boolean effective = epoch.isPresent() && effective(row, purpose, epoch.getAsLong())
            && (purpose != ConsentPurpose.SENSITIVE || serviceEffective);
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
