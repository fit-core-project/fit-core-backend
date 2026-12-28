package com.fitcore.api.domain.trainer.challenge;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 요청 본문. 사용자와 트레이너는 받지 않고 서버가 인증 정보와 linkId 로 정한다. */
public final class ChallengeRequests {
    private ChallengeRequests() {
    }

    public record Profile(
        @NotBlank(message = "별칭을 입력해 주세요.") @Size(max = 40, message = "별칭이 너무 깁니다.") String alias,
        @NotNull(message = "색을 골라 주세요.") ChallengeParticipation.Color color,
        @NotNull(message = "아이콘을 골라 주세요.") ChallengeParticipation.Avatar avatar,
        @Size(max = 160, message = "소개가 너무 깁니다.") String intro,
        @NotNull(message = "주간 목표를 골라 주세요.")
        @Min(value = 1, message = "주간 목표는 1일부터입니다.")
        @Max(value = 7, message = "주간 목표는 7일까지입니다.") Integer weeklyGoal,
        @NotNull(message = "공개 범위를 골라 주세요.") ChallengeParticipation.Visibility visibility
    ) {
    }

    public record Join(
        @NotBlank(message = "별칭을 입력해 주세요.") @Size(max = 40, message = "별칭이 너무 깁니다.") String alias,
        @NotNull(message = "색을 골라 주세요.") ChallengeParticipation.Color color,
        @NotNull(message = "아이콘을 골라 주세요.") ChallengeParticipation.Avatar avatar,
        @Size(max = 160, message = "소개가 너무 깁니다.") String intro,
        @NotNull(message = "주간 목표를 골라 주세요.")
        @Min(value = 1, message = "주간 목표는 1일부터입니다.")
        @Max(value = 7, message = "주간 목표는 7일까지입니다.") Integer weeklyGoal,
        @NotNull(message = "공개 범위를 골라 주세요.") ChallengeParticipation.Visibility visibility,
        @NotBlank(message = "고지 버전이 필요합니다.") String noticeVersion,
        @NotNull(message = "동의가 필요합니다.") @AssertTrue(message = "동의가 필요합니다.") Boolean confirmed
    ) {
    }

    public record Consent(
        @NotBlank(message = "고지 버전이 필요합니다.") String noticeVersion,
        @NotNull(message = "동의가 필요합니다.") @AssertTrue(message = "동의가 필요합니다.") Boolean confirmed
    ) {
    }

    public record Report(@NotBlank(message = "신고할 항목이 필요합니다.") String entryId) {
    }
}
