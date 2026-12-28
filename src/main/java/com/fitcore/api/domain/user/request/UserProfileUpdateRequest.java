package com.fitcore.api.domain.user.request;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import com.fitcore.api.domain.user.dto.BodyComposition;
import com.fitcore.api.domain.user.dto.PainAreas;
import com.fitcore.api.domain.user.dto.StrengthBaseline;
import com.fitcore.api.domain.user.enums.ExperienceLevel;
import com.fitcore.api.domain.user.enums.Gender;
import com.fitcore.api.domain.user.enums.GoalType;
import com.fitcore.api.domain.user.enums.SplitType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Getter
@Setter
@NoArgsConstructor
public class UserProfileUpdateRequest {
    @Size(max = 255)
    private String nickname;
    private Gender gender;
    private LocalDate birthDate;
    @Size(max = 4000)
    private String notes;

    // 피트니스 관련 정보
    private GoalType goalType;
    private SplitType splitType;
    private ExperienceLevel experienceLevel;
    @Min(1) @Max(7)
    private Integer trainingDaysPerWeek;
    @Size(max = 50)
    private String splitLabel;
    @DecimalMin(value = "20.0", message = "bodyWeightKg must be greater than or equal to 20 kg")
    @DecimalMax(value = "300.0", message = "bodyWeightKg must be less than or equal to 300 kg")
    private BigDecimal bodyWeightKg;
    @DecimalMin(value = "1.0", message = "bodyFatPct must be greater than or equal to 1%")
    @DecimalMax(value = "60.0", message = "bodyFatPct must be less than or equal to 60%")
    private BigDecimal bodyFatPct;

    // JSON 타입 필드 (List/Map)
    @Size(max = 7)
    private List<@NotBlank @Size(max = 32) String> availableDays;
    @Size(max = 50)
    private List<@NotBlank @Size(max = 128) String> equipmentAccess;
    @Size(max = 300)
    private List<@NotBlank @Size(max = 128) String> unpreferredExerciseIds;
    @Size(max = 300)
    private List<@NotBlank @Size(max = 128) String> preferredExerciseIds;
    @Valid
    @Size(max = 30)
    private List<@NotNull PainAreas> painAreas;
    @Valid
    @Size(max = 300)
    private List<@NotNull StrengthBaseline> strengthBaseline;
    @Valid
    @Size(max = 1000)
    private List<@NotNull BodyComposition> bodyCompositionSnapshot;
}
