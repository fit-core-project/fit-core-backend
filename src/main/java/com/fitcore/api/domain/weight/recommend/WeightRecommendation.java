package com.fitcore.api.domain.weight.recommend;

import java.util.List;

/**
 * 세트 하나의 중량 추천. weightKg 이 null 이면 추천할 수 없다는 뜻이고, 이유는 reasons 의 코드에 있다.
 *
 * <p>날짜는 문자열이다. 루틴 JSON 을 다루는 JacksonConfig 의 ObjectMapper 에는 java.time 모듈이 없다.
 */
public record WeightRecommendation(
    String recommendationId,
    String exerciseId,
    Double weightKg,
    String confidence,
    List<String> reasons,
    boolean exploration,
    List<Recent> recent,
    String version,
    boolean blocked
) {
    public record Recent(String date, Double weightKg, Integer reps, Double rir) {
    }

    WeightRecommendation withId(String id) {
        return new WeightRecommendation(
            id, exerciseId, weightKg, confidence, reasons, exploration, recent, version, blocked);
    }
}
