package com.fitcore.api.domain.routine.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
// UserProfileEntity 의 JSON 컬럼 값이다. 값으로 비교하지 않으면 Hibernate 가 읽기만 한 계정도 바뀐 것으로 보고 다시 쓴다.
@EqualsAndHashCode
public class Doms {
    @NotBlank(message = "currentDoms bodyPart is required")
    @Size(max = 128)
    private String bodyPart;

    @NotBlank(message = "currentDoms level is required")
    @Pattern(regexp = "(?i)mild|moderate|severe", message = "currentDoms level must be mild, moderate, or severe")
    private String level;

    private LocalDate recordedAt;
}
