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

/**
 * Trainer-member connection, opened only by an approved membership. An open row is not proof of access: use
 * TrainerLinks, which also checks both accounts and the approval.
 */
@Entity
@Table(name = "trainer_links")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class TrainerLinkEntity {
    @Id
    @UuidGenerator
    @Column(name = "link_id", length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "trainer_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String trainerId;

    @Column(name = "member_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String memberId;

    @Column(name = "trainer_epoch", nullable = false)
    private long trainerEpoch;

    @Column(name = "member_epoch", nullable = false)
    private long memberEpoch;

    /** TRUE while open, NULL once revoked, so the unique key allows one open link per pair. */
    @Builder.Default
    @Column(name = "active_marker")
    private Boolean activeMarker = true;

    /** UTC */
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** UTC */
    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    /** UTC. Set while paused. The link stays open, so activeMarker alone never proves access. */
    @Column(name = "paused_at")
    private LocalDateTime pausedAt;

    public boolean involves(String userId) {
        return trainerId.equals(userId) || memberId.equals(userId);
    }

    public void revoke(LocalDateTime now) {
        this.revokedAt = now;
        this.activeMarker = null;
    }
}
