package com.fitcore.api.domain.trainer.challenge;

import java.time.LocalDate;
import java.util.List;

import com.fitcore.api.domain.trainer.challenge.ChallengeParticipation.Avatar;
import com.fitcore.api.domain.trainer.challenge.ChallengeParticipation.Color;
import com.fitcore.api.domain.trainer.challenge.ChallengeParticipation.Visibility;

/**
 * 챌린지 화면 응답. 다른 참가자의 사용자 ID, 완료 일수, 목표, 운동 날짜, 원점수는 여기에 넣지 않는다.
 * me 와 delta 의 my* 값은 요청한 본인 것이다.
 */
public record ChallengeBoardResponse(
    LocalDate weekStart,
    LocalDate weekEnd,
    LocalDate countedThrough,
    Status status,
    int minimumMembers,
    Me me,
    List<Entry> entries,
    Delta delta
) {
    public enum Status { NOT_JOINED, PRIVATE, SUPPRESSED, OPEN }

    public enum DeltaStatus { OFF, NO_DATA, NOT_SHARED, SUPPRESSED, OPEN }

    public record Me(
        String alias,
        Color color,
        Avatar avatar,
        String intro,
        Visibility visibility,
        Integer weeklyGoal,
        Integer nextWeeklyGoal,
        int completedDays,
        Integer achievementPercent,
        boolean profileHidden
    ) {
    }

    public record Entry(
        String entryId,
        Integer rank,
        String alias,
        Color color,
        Avatar avatar,
        String intro,
        int achievementPercent,
        boolean mine,
        boolean hidden
    ) {
    }

    public record Delta(
        DeltaStatus status,
        int minimumMembers,
        Integer myDelta,
        LocalDate myFrom,
        LocalDate myTo,
        List<DeltaEntry> entries
    ) {
    }

    public record DeltaEntry(String alias, Color color, Avatar avatar, int delta, boolean mine) {
    }
}
