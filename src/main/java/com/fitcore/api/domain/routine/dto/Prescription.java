package com.fitcore.api.domain.routine.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.math.BigDecimal;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fitcore.api.domain.weight.recommend.WeightRecommendation;

import jakarta.validation.constraints.Min;

@Getter
@Setter
@ToString
@NoArgsConstructor
public class Prescription {
    @Min(1)
    private int setIndex;
    private String setType;
    private int targetReps;
    private BigDecimal targetWeightKg;
    @JsonSetter(nulls = Nulls.SKIP)
    private int targetRir = 2;
    private int targetRestSec;
    /** 서버가 응답에만 넣는다. AI 나 클라이언트가 보낸 값은 읽지 않고, 저장하는 루틴에도 넣지 않는다. */
    @ToString.Exclude
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private WeightRecommendation weightRecommendation;
}
