package com.fitcore.api.domain.weight.feedback;

import java.math.BigDecimal;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 추천에 대한 결정과 실제 결과. 응답을 그대로 다시 보내도 되도록 exerciseId 같은 다른 필드는 받아서 버린다.
 *
 * <p>정수와 선택지는 BigDecimal 과 문자열로 받는다. 정수나 enum 으로 받으면 Jackson 이 1.5 를 1 로 자르고 0 을 첫 번째
 * 선택지로 바꿔 받아들인다. 소수 자릿수 제한은 1e-999999999 같은 값을 반올림하느라 멈추지 않게 한다.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WeightFeedbackRequest(
    @NotBlank @Size(max = 36) String recommendationId,
    @NotNull @Pattern(regexp = "ACCEPTED|MODIFIED|REJECTED") String decision,
    @PositiveOrZero @DecimalMax("500") @Digits(integer = 3, fraction = 20) BigDecimal actualWeightKg,
    @PositiveOrZero @DecimalMax("50") @Digits(integer = 2, fraction = 0) BigDecimal actualReps,
    @PositiveOrZero @DecimalMax("10") @Digits(integer = 2, fraction = 20) BigDecimal actualRir,
    Boolean failed,
    Boolean formIssue,
    Boolean pain,
    @Size(max = 1000) String reason,
    @Pattern(regexp = "WORKING|WARMUP|DROP|ASSISTED|FORCED") String setType,
    @PositiveOrZero @DecimalMax("3600") @Digits(integer = 4, fraction = 0) BigDecimal restSeconds,
    @Size(max = 1000) String stopReason
) {
    /** Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
