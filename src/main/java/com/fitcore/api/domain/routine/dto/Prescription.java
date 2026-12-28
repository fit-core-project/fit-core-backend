package com.fitcore.api.domain.routine.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.math.BigDecimal;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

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
}
