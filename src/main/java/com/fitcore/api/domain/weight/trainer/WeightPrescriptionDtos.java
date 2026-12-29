package com.fitcore.api.domain.weight.trainer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 요청·응답 모양. Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 toString 을 모두 가린다.
 *
 * <p>요청의 횟수는 BigDecimal, 날짜는 문자열로 받는다. 정수나 날짜로 받으면 Jackson 이 1.5 를 1 로 자르거나 숫자를 날짜로
 * 바꿔 받아들일 수 있다.
 */
final class WeightPrescriptionDtos {
    private static final String REDACTED = "[redacted]";
    private static final String MAX_KG = "500";
    private static final String MAX_REPS = "50";

    private WeightPrescriptionDtos() {
    }

    /** trainerId 는 트레이너의 계정 ID 나 그 트레이너와의 linkId. 끌 때는 보지 않으므로 형식도 검증하지 않는다. */
    record SharingRequest(@NotNull Boolean enabled, String trainerId) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 저장된 값이 아니라 지금 실제로 유효한지. 꺼져 있으면 trainerId 는 null. */
    record Sharing(boolean enabled, String trainerId, @JsonInclude(JsonInclude.Include.NON_NULL) String linkId) {
        static final Sharing OFF = new Sharing(false, null, null);

        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 운동 ID 는 경로로만 받는다. */
    record PrescriptionRequest(
        @DecimalMin(value = "0", inclusive = false) @DecimalMax(MAX_KG) @Digits(integer = 3, fraction = 2)
        BigDecimal weightKg,
        Boolean fixed,
        @DecimalMin(value = "0", inclusive = false) @DecimalMax(MAX_KG) @Digits(integer = 3, fraction = 2)
        BigDecimal maxWeightKg,
        @DecimalMin(value = "0", inclusive = false) @DecimalMax("100") @Digits(integer = 3, fraction = 2)
        BigDecimal unitKg,
        @DecimalMin("1") @DecimalMax(MAX_REPS) @Digits(integer = 2, fraction = 0) BigDecimal minReps,
        @DecimalMin("1") @DecimalMax(MAX_REPS) @Digits(integer = 2, fraction = 0) BigDecimal maxReps,
        @DecimalMin("0") @DecimalMax("10") @Digits(integer = 2, fraction = 1) BigDecimal targetRir,
        @Pattern(regexp = "\\d{4}-\\d{2}-\\d{2}") String deloadUntil,
        @DecimalMin(value = "0", inclusive = false) @DecimalMax(value = "100", inclusive = false)
        @Digits(integer = 2, fraction = 2) BigDecimal deloadPercent,
        @Size(max = 500) String note
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 정하지 않은 값은 null. 저장하기 전의 값과 DB 에서 읽은 값이 같은 모양이 되도록 끝의 0 을 지운다. */
    record Prescription(
        String exerciseId, BigDecimal weightKg, boolean fixed, BigDecimal maxWeightKg, BigDecimal unitKg,
        Integer minReps, Integer maxReps, BigDecimal targetRir, LocalDate deloadUntil, BigDecimal deloadPercent,
        String note
    ) {
        Prescription {
            weightKg = plain(weightKg);
            maxWeightKg = plain(maxWeightKg);
            unitKg = plain(unitKg);
            targetRir = plain(targetRir);
            deloadPercent = plain(deloadPercent);
        }

        /** 무엇이든 하나는 정했는지. fixed 는 다른 값에 붙는 표시라 세지 않는다. */
        boolean useful() {
            return weightKg != null || maxWeightKg != null || unitKg != null || minReps != null || maxReps != null
                || targetRir != null || deloadUntil != null || deloadPercent != null || note != null;
        }

        boolean contradictory() {
            return fixed && weightKg == null
                || weightKg != null && maxWeightKg != null && weightKg.compareTo(maxWeightKg) > 0
                || minReps != null && maxReps != null && minReps > maxReps;
        }

        /** 디로드 기간이 지났으면 그 비율도 더는 적용하지 않는다. 마지막 날은 포함한다. */
        Prescription on(LocalDate today) {
            return deloadUntil == null || !deloadUntil.isBefore(today) ? this
                : new Prescription(exerciseId, weightKg, fixed, maxWeightKg, unitKg, minReps, maxReps, targetRir,
                    null, null, note);
        }

        /** 이 JSON 응답과 같은 키. 값이 없는 키도 null 로 넣는다. 날짜는 JSON 처럼 ISO 문자열이다. */
        Map<String, Object> toMap() {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("exerciseId", exerciseId);
            values.put("weightKg", weightKg);
            values.put("fixed", fixed);
            values.put("maxWeightKg", maxWeightKg);
            values.put("unitKg", unitKg);
            values.put("minReps", minReps);
            values.put("maxReps", maxReps);
            values.put("targetRir", targetRir);
            values.put("deloadUntil", deloadUntil == null ? null : deloadUntil.toString());
            values.put("deloadPercent", deloadPercent);
            values.put("note", note);
            return Collections.unmodifiableMap(values);
        }

        @Override
        public String toString() {
            return REDACTED;
        }

        /** 60.00 은 60, 2.50 은 2.5. 정수를 6E+1 로 쓰지 않는다. */
        private static BigDecimal plain(BigDecimal value) {
            if (value == null) {
                return null;
            }
            BigDecimal stripped = value.stripTrailingZeros();
            return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
        }
    }
}
