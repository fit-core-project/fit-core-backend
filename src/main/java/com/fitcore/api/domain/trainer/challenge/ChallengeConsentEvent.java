package com.fitcore.api.domain.trainer.challenge;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

import org.hibernate.annotations.UuidGenerator;

/** 어떤 고지 버전에 언제 동의하고 철회했는지 남긴다. 추가만 하고 고치지 않는다. */
@Entity
@Table(name = "trainer_challenge_consent_events")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ChallengeConsentEvent {
    public enum Item { JOIN, DELTA }

    /** EXPIRED 는 회원이 철회한 것이 아니라 연결 해제나 정지로 효력이 끝난 경우. */
    public enum Action { GRANTED, WITHDRAWN, EXPIRED }

    @Id
    @UuidGenerator
    @Column(name = "event_id", length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "user_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String userId;

    @Column(name = "link_id", nullable = false, length = 36)
    private String linkId;

    @Enumerated(EnumType.STRING)
    @Column(name = "consent_item", nullable = false, length = 16)
    private Item item;

    @Enumerated(EnumType.STRING)
    @Column(name = "consent_action", nullable = false, length = 16)
    private Action action;

    @Column(name = "notice_version", nullable = false, length = 40)
    private String noticeVersion;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    ChallengeConsentEvent(String userId, String linkId, Item item, Action action, String noticeVersion,
                          LocalDateTime occurredAt) {
        this.userId = userId;
        this.linkId = linkId;
        this.item = item;
        this.action = action;
        this.noticeVersion = noticeVersion;
        this.occurredAt = occurredAt;
    }
}
