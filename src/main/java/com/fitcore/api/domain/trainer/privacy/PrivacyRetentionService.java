package com.fitcore.api.domain.trainer.privacy;

import java.time.LocalDate;
import java.util.List;
import java.util.OptionalLong;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/** 보관 기간이 지났거나 근거가 사라진 자료를 지운다. 기능을 꺼도 계속 실행한다. 여러 번 실행해도 안전하다. */
@Service
@RequiredArgsConstructor
public class PrivacyRetentionService {

    private final JdbcTemplate jdbc;
    private final PrivacyAccessGate access;
    private final PrivacyConsentService consentService;

    public void purge(LocalDate today) {
        LocalDate rawCutoff = today.minusDays(PrivacyPolicy.RAW_RETENTION_DAYS);
        jdbc.update("DELETE FROM trainer_privacy_corrections WHERE occurred_on < ?", rawCutoff);
        jdbc.update("DELETE FROM trainer_privacy_ai_daily WHERE metric_date < ?", rawCutoff);
        jdbc.update("DELETE FROM trainer_privacy_ai_contributors WHERE metric_date < ?", rawCutoff);
        jdbc.update("DELETE FROM trainer_privacy_reports WHERE window_end < ?",
            today.minusDays(PrivacyPolicy.REPORT_RETENTION_DAYS));
        cleanUpClosedAccounts();
        dropIneffectiveCorrections();
    }

    /** 정지, 역할 변경, 안내문 변경으로 효력을 잃은 동의에 연결된 수정 기록을 지운다. */
    void dropIneffectiveCorrections() {
        List<Subject> subjects = jdbc.query(
            "SELECT user_id, subject_key, notice_version, access_epoch FROM trainer_privacy_consents"
                + " WHERE purpose = 'QUALITY' AND subject_key IS NOT NULL",
            (rs, n) -> new Subject(rs.getString("user_id"), rs.getString("subject_key"),
                rs.getString("notice_version"), rs.getLong("access_epoch")));
        for (Subject subject : subjects) {
            OptionalLong epoch = access.activeMemberEpoch(subject.userId());
            boolean effective = epoch.isPresent() && epoch.getAsLong() == subject.accessEpoch()
                && ConsentPurpose.QUALITY.version().equals(subject.version());
            if (!effective) {
                jdbc.update("DELETE FROM trainer_privacy_corrections WHERE subject_key = ?", subject.subjectKey());
            }
        }
    }

    /**
     * 탈퇴 처리에 연결하지 않았을 때의 안전망. 탈퇴한 계정은 모두 철회하고, 완전히 지워진 계정은 이력까지 지운다.
     * 테이블끼리 비교하면 운영 DB 의 콜레이션이 다를 때 실패하므로 id 를 하나씩 넘긴다.
     */
    private void cleanUpClosedAccounts() {
        List<String> userIds = jdbc.queryForList(
            "SELECT user_id FROM trainer_privacy_consents UNION SELECT user_id FROM trainer_privacy_consent_audit",
            String.class);
        for (String userId : userIds) {
            List<Integer> deleted = jdbc.queryForList(
                "SELECT is_deleted FROM user_profiles WHERE user_id = ?", Integer.class, userId);
            if (deleted.isEmpty()) {
                jdbc.update("DELETE FROM trainer_privacy_consents WHERE user_id = ?", userId);
                jdbc.update("DELETE FROM trainer_privacy_consent_audit WHERE user_id = ?", userId);
            } else if (deleted.getFirst() == 1) {
                consentService.withdrawAll(userId);
            }
        }
    }

    private record Subject(String userId, String subjectKey, String version, long accessEpoch) {
    }
}
