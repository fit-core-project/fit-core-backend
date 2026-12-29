package com.fitcore.api.domain.weight.feedback;

import java.math.BigDecimal;
import java.util.List;

/** 본인 결과의 합계. 실제 중량을 기록한 결과가 없으면 meanAbsoluteErrorKg 는 null 이다. */
public record WeightAnalytics(
    long count, long adopted, long modified, long rejected, long targetMet, long tooLight, long tooHeavy,
    long failures, BigDecimal meanAbsoluteErrorKg, List<EquipmentError> byEquipment
) {
    static final WeightAnalytics EMPTY = new WeightAnalytics(0, 0, 0, 0, 0, 0, 0, 0, null, List.of());

    public record EquipmentError(String equipmentId, long count, BigDecimal meanAbsoluteErrorKg) {
    }
}
