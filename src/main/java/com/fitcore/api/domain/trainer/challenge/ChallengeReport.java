package com.fitcore.api.domain.trainer.challenge;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.UuidGenerator;

/** 별칭·소개 신고. 신고한 사람에게는 바로 가려지고, 같은 버전에 신고가 모이면 모두에게 가려진다. */
@Entity
@Table(name = "trainer_challenge_reports")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ChallengeReport {
    @Id
    @UuidGenerator
    @Column(name = "report_id", length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "participation_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String participationId;

    @Column(name = "reporter_user_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String reporterUserId;

    @Column(name = "profile_version", nullable = false)
    private int profileVersion;

    ChallengeReport(String participationId, String reporterUserId) {
        this.participationId = participationId;
        this.reporterUserId = reporterUserId;
    }

    void coverVersion(int version) {
        this.profileVersion = version;
    }
}
