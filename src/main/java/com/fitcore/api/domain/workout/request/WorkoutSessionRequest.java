package com.fitcore.api.domain.workout.request;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.LocalDate;
import java.util.List;

import com.fitcore.api.domain.routine.dto.Doms;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Getter
@Setter
@ToString
@NoArgsConstructor
public class WorkoutSessionRequest {
    @NotNull
    private LocalDate workoutDate;
    @Size(max = 64)
    private String splitLabel;
    @Size(max = 36)
    private String sourceRoutineFinalId;
    private String programId;
    private String programItemId;
    @Min(0)
    private Short timeAvailableMin;
    @Min(0)
    private Short durationMin;
    @NotBlank
    @Size(max = 16)
    private String readinessLevel = "normal"; // 기본값

    /** Optional free-text note on the whole session (summary screen). */
    @Size(max = 1000)
    private String sessionNote;

    // JSON 필드 (프론트에서 Map 형태로 전송)
    @Size(max = 64)
    private List<@NotBlank @Size(max = 128) String> currentPainAreas;
    @Size(max = 64)
    private List<@Valid @NotNull Doms> currentDoms;
    @Size(max = 64)
    private List<@NotBlank @Size(max = 128) String> unavailableEquipment;

    // 세트 정보 리스트
    @NotEmpty
    @Valid
    @Size(max = 500)
    private List<@NotNull WorkoutSetRequest> sets;
}
