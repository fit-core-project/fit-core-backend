package com.fitcore.api.domain.user.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.OptBoolean;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@Getter
@Setter
@NoArgsConstructor(onConstructor_ = @JsonCreator)
@AllArgsConstructor
@Builder
// UserProfileEntity 의 JSON 컬럼 값이다. 값으로 비교하지 않으면 Hibernate 가 읽기만 한 계정도 바뀐 것으로 보고 다시 쓴다.
@EqualsAndHashCode
public class BodyComposition {
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "uuuu-MM-dd", lenient = OptBoolean.FALSE)
    private LocalDate measuredAt;

    /** Optional score transcribed from a report. Never inferred from body measurements. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Min(1) @Max(200)
    private Integer inBodyScore;

    @JsonSetter("inBodyScore")
    public void setInBodyScore(Object score) {
        // Jackson's default Integer coercion truncates fractional input.
        if (score != null && !(score instanceof Integer)) {
            throw new IllegalArgumentException("inBodyScore must be an integer");
        }
        this.inBodyScore = (Integer) score;
    }

    private String source;
    private String sourceVendor;
    @DecimalMin(value = "20.0", message = "bodyWeightKg must be greater than or equal to 20 kg")
    @DecimalMax(value = "300.0", message = "bodyWeightKg must be less than or equal to 300 kg")
    private Double bodyWeightKg;
    @DecimalMin(value = "5.0", message = "skeletalMuscleMassKg must be greater than or equal to 5 kg")
    @DecimalMax(value = "100.0", message = "skeletalMuscleMassKg must be less than or equal to 100 kg")
    private Double skeletalMuscleMassKg;
    @DecimalMin(value = "0.5", message = "bodyFatMassKg must be greater than or equal to 0.5 kg")
    @DecimalMax(value = "200.0", message = "bodyFatMassKg must be less than or equal to 200 kg")
    private Double bodyFatMassKg;
    @DecimalMin(value = "1.0", message = "bodyFatPct must be greater than or equal to 1%")
    @DecimalMax(value = "60.0", message = "bodyFatPct must be less than or equal to 60%")
    private Double bodyFatPct;
    @DecimalMin(value = "10.0", message = "fatFreeMassKg must be greater than or equal to 10 kg")
    @DecimalMax(value = "250.0", message = "fatFreeMassKg must be less than or equal to 250 kg")
    private Double fatFreeMassKg;
    @DecimalMin(value = "0.4", message = "waistHipRatio must be greater than or equal to 0.4")
    @DecimalMax(value = "1.5", message = "waistHipRatio must be less than or equal to 1.5")
    private Double waistHipRatio;
    @Min(value = 1, message = "visceralFatLevel must be greater than or equal to 1")
    @Max(value = 30, message = "visceralFatLevel must be less than or equal to 30")
    private Integer visceralFatLevel;
}
