package com.fitcore.api.domain.trainer.challenge;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;

import org.hibernate.annotations.UuidGenerator;

/** 한 회원이 한 트레이너 그룹에 직접 참가한 기록. 참가를 취소하면 행을 지운다. */
@Entity
@Table(name = "trainer_challenge_participations")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder(access = AccessLevel.PACKAGE)
public class ChallengeParticipation {
    public enum Color { BLUE, GREEN, ORANGE, PURPLE }

    public enum Avatar { DUMBBELL, MOUNTAIN, LEAF, STAR, BIKE, WAVES }

    public enum Visibility { GROUP, PRIVATE }

    @Id
    @UuidGenerator
    @Column(name = "participation_id", length = 36, columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "trainer_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String trainerId;

    @Column(name = "user_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String userId;

    @Column(name = "link_id", nullable = false, length = 36)
    private String linkId;

    @Column(name = "member_epoch", nullable = false)
    private long memberEpoch;

    @Column(name = "trainer_epoch", nullable = false)
    private long trainerEpoch;

    @Column(name = "alias", nullable = false, length = 24)
    private String alias;

    @Column(name = "alias_key", nullable = false, length = 24)
    private String aliasKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "color", nullable = false, length = 16)
    private Color color;

    @Enumerated(EnumType.STRING)
    @Column(name = "avatar", nullable = false, length = 16)
    private Avatar avatar;

    @Column(name = "intro", length = 80)
    private String intro;

    @Enumerated(EnumType.STRING)
    @Column(name = "visibility", nullable = false, length = 16)
    private Visibility visibility;

    @Column(name = "goal_days", nullable = false)
    private int goalDays;

    /** goalDays 가 적용되기 시작하는 월요일. */
    @Column(name = "goal_from", nullable = false)
    private LocalDate goalFrom;

    @Column(name = "next_goal_days")
    private Integer nextGoalDays;

    @Column(name = "next_goal_from")
    private LocalDate nextGoalFrom;

    /** 별칭이나 소개가 바뀔 때 커진다. 신고는 신고 당시 버전에만 효력이 있다. */
    @Column(name = "profile_version", nullable = false)
    private int profileVersion;

    @Column(name = "join_notice_version", nullable = false, length = 40)
    private String joinNoticeVersion;

    @Column(name = "joined_at", nullable = false)
    private LocalDateTime joinedAt;

    @Column(name = "delta_notice_version", length = 40)
    private String deltaNoticeVersion;

    @Column(name = "delta_consented_at")
    private LocalDateTime deltaConsentedAt;

    /** 그 주에 고정된 목표. 참가한 첫 주처럼 아직 적용된 목표가 없으면 null. */
    Integer goalFor(LocalDate weekStart) {
        if (nextGoalFrom != null && !weekStart.isBefore(nextGoalFrom)) {
            return nextGoalDays;
        }
        return weekStart.isBefore(goalFrom) ? null : goalDays;
    }

    /** 이번 주 목표는 그대로 두고 다음 주 월요일부터 바꾼다. */
    void changeGoal(int days, LocalDate weekStart) {
        Integer fixed = goalFor(weekStart);
        if (fixed == null) {
            goalDays = days;
            return;
        }
        goalDays = fixed;
        nextGoalDays = days;
        nextGoalFrom = weekStart.plusWeeks(1);
    }

    void changeProfile(ChallengeText.Alias newAlias, String newIntro, Color newColor, Avatar newAvatar,
                       Visibility newVisibility) {
        if (!alias.equals(newAlias.value()) || !Objects.equals(intro, newIntro)) {
            profileVersion++;
        }
        alias = newAlias.value();
        aliasKey = newAlias.key();
        intro = newIntro;
        color = newColor;
        avatar = newAvatar;
        visibility = newVisibility;
    }

    boolean isPublic() {
        return visibility == Visibility.GROUP;
    }

    boolean sharesDelta(String currentNoticeVersion) {
        return isPublic() && currentNoticeVersion.equals(deltaNoticeVersion);
    }

    void shareDelta(String noticeVersion, LocalDateTime at) {
        deltaNoticeVersion = noticeVersion;
        deltaConsentedAt = at;
    }

    void stopDelta() {
        deltaNoticeVersion = null;
        deltaConsentedAt = null;
    }
}
