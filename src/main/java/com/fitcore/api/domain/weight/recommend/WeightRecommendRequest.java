package com.fitcore.api.domain.weight.recommend;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** exerciseId 말고는 모두 없어도 된다. 누구의 기록인지는 받지 않는다. */
public record WeightRecommendRequest(
    @NotBlank @Size(max = 128) String exerciseId,
    @Size(max = 128) String exerciseName,
    @Size(max = 64) String equipmentId,
    @Min(1) @Max(100) Integer setIndex,
    @Min(1) @Max(100) Integer targetReps,
    @DecimalMin("0") @DecimalMax("10") Double targetRir,
    @Pattern(regexp = "(?i)low|normal|high", message = "readiness must be LOW, NORMAL, or HIGH") String readiness,
    @DecimalMin("0") @DecimalMax("24") Double sleepHours,
    @Min(0) @Max(5) Integer doms,
    Boolean pain,
    @Size(max = 100) List<@NotNull @Valid PreviousSet> previousSets
) {
    /**
     * 오늘 이 운동에서 이미 한 세트.
     *
     * @param unit weightKg 가 무엇을 잰 kg 인지. 추천 응답의 unit 과 같은 값이다. 없으면 전체 무게(KG)를 물을 때만 쓴다
     */
    public record PreviousSet(
        @DecimalMin("0") @DecimalMax("500") Double weightKg,
        @Min(0) @Max(100) Integer reps,
        @DecimalMin("0") @DecimalMax("10") Double rir,
        Boolean failed,
        Boolean formIssue,
        Boolean pain,
        @Pattern(regexp = "(?i)working|warmup|drop|assisted|forced",
            message = "setType must be WORKING, WARMUP, DROP, ASSISTED, or FORCED") String setType,
        @Min(0) @Max(3600) Integer restSeconds,
        @Size(max = 200) String stopReason,
        @Pattern(regexp = "KG|PER_HAND_KG|ASSIST_KG|BODYWEIGHT|SECONDS",
            message = "unit must be KG, PER_HAND_KG, ASSIST_KG, BODYWEIGHT, or SECONDS") String unit
    ) {
        /** 단위를 보내지 않는 세트. */
        public PreviousSet(Double weightKg, Integer reps, Double rir, Boolean failed, Boolean formIssue, Boolean pain,
                           String setType, Integer restSeconds, String stopReason) {
            this(weightKg, reps, rir, failed, formIssue, pain, setType, restSeconds, stopReason, null);
        }
    }
}
