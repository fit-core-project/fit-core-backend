package com.fitcore.api.domain.trainer.link.entity;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

import org.hibernate.annotations.UuidGenerator;

/** Single-use routine invitation. Only the hash of the code is stored. All times are UTC. */
@Entity
@Table(name = "trainer_invites")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class TrainerInviteEntity {
    @Id
    @UuidGenerator
    @Column(name = "invite_id", length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "trainer_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String trainerId;

    @Column(name = "trainer_epoch", nullable = false)
    private long trainerEpoch;

    @Column(name = "routine_final_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String routineFinalId;

    @Column(name = "code_hash", nullable = false, length = 64, columnDefinition = "CHAR(64)")
    private String codeHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    @Column(name = "used_at")
    private LocalDateTime usedAt;

    @Column(name = "member_id", length = 36, columnDefinition = "CHAR(36)")
    private String memberId;

    @Column(name = "link_id", length = 36, columnDefinition = "CHAR(36)")
    private String linkId;

    @Column(name = "copied_final_id", length = 36, columnDefinition = "CHAR(36)")
    private String copiedFinalId;

    /** @param currentEpoch the trainer's current epoch; an invite from an earlier one can never be used again. */
    public TrainerInviteStatus status(LocalDateTime now, long currentEpoch) {
        if (usedAt != null) return TrainerInviteStatus.USED;
        if (revokedAt != null || trainerEpoch != currentEpoch) return TrainerInviteStatus.REVOKED;
        return now.isBefore(expiresAt) ? TrainerInviteStatus.ACTIVE : TrainerInviteStatus.EXPIRED;
    }

    public void revoke(LocalDateTime now) {
        this.revokedAt = now;
    }

    public void use(String memberId, String linkId, String copiedFinalId, LocalDateTime now) {
        this.memberId = memberId;
        this.linkId = linkId;
        this.copiedFinalId = copiedFinalId;
        this.usedAt = now;
    }
}
