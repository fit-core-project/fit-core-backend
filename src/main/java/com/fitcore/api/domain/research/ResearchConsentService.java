package com.fitcore.api.domain.research;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import lombok.RequiredArgsConstructor;

/**
 * 연구 목적별 선택 동의와 철회. 다른 동의와 서로 대신하지 않는다.
 *
 * <p>사용자 행을 먼저 잠가 같은 사람의 동의, 철회, 정지, 탈퇴와 순서를 정한다. MariaDB 의 기본 REPEATABLE READ 에서는
 * 잠금을 기다린 뒤에도 예전 값을 읽을 수 있어 READ COMMITTED 로 처리한다.
 */
@Service
@RequiredArgsConstructor
public class ResearchConsentService {

    /** 실제 활성 회원. 소유자 샌드박스의 합성 계정, 트레이너, 관리자는 연구에 넣지 않는다. user_profiles 의 별칭은 u 다. */
    static final String ELIGIBLE =
        "u.is_deleted = 0 AND u.status = 'ACTIVE' AND u.account_role = 'MEMBER' AND u.sandbox_owner_id IS NULL";

    /** 하루에 새로 동의할 수 있는 횟수. 철회는 동의한 만큼만 생기므로 따로 막지 않는다. */
    static final int DAILY_GRANT_LIMIT = 20;
    private static final int HISTORY_LIMIT = 50;

    private static final String SELECT_CONSENTS =
        "SELECT purpose, notice_version, access_epoch, granted_at, counted_from, ended_at, end_reason"
            + " FROM research_consents WHERE user_id = ?";

    private static final RowMapper<Consent> CONSENT = (rs, n) -> new Consent(
        ResearchPurpose.valueOf(rs.getString("purpose")), rs.getString("notice_version"), rs.getLong("access_epoch"),
        rs.getObject("granted_at", LocalDateTime.class), rs.getObject("counted_from", LocalDate.class),
        rs.getObject("ended_at", LocalDateTime.class), rs.getString("end_reason"));

    private final JdbcTemplate jdbc;

    /** 역할이 바뀐 사용자도 예전 동의를 보고 철회할 수 있도록 회원인지 확인하지 않는다. */
    @Transactional(readOnly = true)
    public ResearchConsentOverview overview(String userId) {
        OptionalLong epoch = eligibleEpoch(userId, "");
        List<Consent> open = openConsents(userId);
        return new ResearchConsentOverview(
            Arrays.stream(ResearchPurpose.values()).map(purpose -> state(purpose, open, epoch)).toList(),
            jdbc.query(SELECT_CONSENTS + " ORDER BY consent_id DESC LIMIT " + HISTORY_LIMIT, CONSENT, userId).stream()
                .map(consent -> new ResearchConsentOverview.History(consent.purpose(), consent.version(),
                    iso(consent.grantedAt()), consent.countedFrom().toString(), iso(consent.endedAt()),
                    consent.endReason()))
                .toList());
    }

    /** version 은 회원이 화면에서 본 안내문의 버전이다. 이미 효력이 있으면 처음 동의한 시각을 그대로 둔다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void grant(String userId, ResearchPurpose purpose, String version) {
        long epoch = eligibleEpoch(userId, " FOR UPDATE")
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        if (!purpose.version().equals(version)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        if (openConsents(userId).stream().anyMatch(consent -> consent.effective(purpose, epoch))) {
            return;
        }

        LocalDateTime now = ResearchPolicy.utcNow();
        Integer recentGrants = jdbc.queryForObject(
            "SELECT COUNT(*) FROM research_consents WHERE user_id = ? AND granted_at > ?",
            Integer.class, userId, now.minusDays(1));
        if (recentGrants != null && recentGrants >= DAILY_GRANT_LIMIT) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        end(userId, purpose, "LAPSED", now);
        jdbc.update("INSERT INTO research_consents"
                + " (user_id, purpose, notice_version, access_epoch, granted_at, counted_from) VALUES (?, ?, ?, ?, ?, ?)",
            userId, purpose.name(), version, epoch, now, countedFrom(now));
    }

    /**
     * 역할과 상태에 관계없이 할 수 있고, 동의한 적이 없으면 아무 일도 하지 않는다. 만들고 있는 보고서가 있으면 그 보고서가
     * 끝난 뒤에 처리되므로, 이 메서드가 끝난 뒤에 생기는 보고서에는 이 회원이 들어가지 않는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void withdraw(String userId, ResearchPurpose purpose) {
        jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", String.class, userId);
        end(userId, purpose, "USER", ResearchPolicy.utcNow());
    }

    /** 동의한 순간이 월요일이어도 그 다음 월요일이다. 언제 동의했든 한 주 전체를 동의한 주만 센다. */
    static LocalDate countedFrom(LocalDateTime grantedAtUtc) {
        return grantedAtUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(ResearchPolicy.KST).toLocalDate()
            .with(TemporalAdjusters.next(DayOfWeek.MONDAY));
    }

    private void end(String userId, ResearchPurpose purpose, String reason, LocalDateTime now) {
        jdbc.update("UPDATE research_consents SET ended_at = ?, end_reason = ?"
            + " WHERE user_id = ? AND purpose = ? AND ended_at IS NULL", now, reason, userId, purpose.name());
    }

    private OptionalLong eligibleEpoch(String userId, String lock) {
        return jdbc.queryForList("SELECT u.access_epoch FROM user_profiles u WHERE u.user_id = ? AND " + ELIGIBLE + lock,
            Long.class, userId).stream().mapToLong(Long::longValue).findFirst();
    }

    private List<Consent> openConsents(String userId) {
        return jdbc.query(SELECT_CONSENTS + " AND ended_at IS NULL", CONSENT, userId);
    }

    private static ResearchConsentOverview.State state(ResearchPurpose purpose, List<Consent> open, OptionalLong epoch) {
        Consent stored = open.stream().filter(consent -> consent.purpose() == purpose).findFirst().orElse(null);
        boolean effective = stored != null && epoch.isPresent() && stored.effective(purpose, epoch.getAsLong());
        return new ResearchConsentOverview.State(purpose, effective, epoch.isPresent(), stored != null && !effective,
            purpose.version(), stored == null ? null : iso(stored.grantedAt()),
            stored == null ? null : stored.countedFrom().toString(), purpose.notice());
    }

    private static String iso(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC).toString();
    }

    private record Consent(ResearchPurpose purpose, String version, long accessEpoch, LocalDateTime grantedAt,
                           LocalDate countedFrom, LocalDateTime endedAt, String endReason) {

        /** 안내문이 바뀌었거나, 정지·복구·역할 변경으로 계정의 epoch 가 올랐으면 효력이 없다. */
        boolean effective(ResearchPurpose wanted, long epoch) {
            return purpose == wanted && endedAt == null && wanted.version().equals(version) && accessEpoch == epoch;
        }
    }
}
