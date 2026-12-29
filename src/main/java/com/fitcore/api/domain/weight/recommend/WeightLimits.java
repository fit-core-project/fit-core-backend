package com.fitcore.api.domain.weight.recommend;

import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static com.fitcore.api.domain.weight.recommend.WeightMaps.flag;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.number;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.text;

/**
 * 트레이너 처방을 엔진이 아는 제한으로 바꾼다. 엔진에는 디로드 비율과 "고정하지 않은 처방 중량" 자리가 없어 둘 다 상한으로
 * 넣는다. 어느 쪽이든 처방보다 무거워지지는 않는다.
 */
record WeightLimits(Double maxKg, Double fixedKg, boolean deload) {

    /** @param lastKg 직전 세션에서 가장 무거웠던 본 세트. 디로드 비율의 기준이고 없으면 null */
    static WeightLimits of(Map<String, Object> trainer, Double lastKg, LocalDate today) {
        Double prescribed = number(trainer, "weightKg");
        // 끝나는 날 없이 비율만 정한 디로드는 트레이너가 지울 때까지 계속된다.
        String until = text(trainer, "deloadUntil");
        boolean deload = until == null ? number(trainer, "deloadPercent") != null
            : !today.isAfter(LocalDate.parse(until));
        Double percent = deload ? number(trainer, "deloadPercent") : null;

        Double deloadCap = null;
        if (percent != null) {
            Double base = smallest(prescribed, lastKg);
            deloadCap = base == null ? null : base * (1 - percent / 100);
        }
        // 비율이 정해진 디로드 기간에는 고정 중량도 줄인다. 고정값으로 넘기면 엔진이 그대로 돌려준다.
        boolean fixed = flag(trainer, "fixed") && prescribed != null && deloadCap == null;
        return new WeightLimits(
            smallest(number(trainer, "maxWeightKg"), fixed ? null : prescribed, deloadCap),
            fixed ? prescribed : null, deload);
    }

    private static Double smallest(Double... values) {
        return Stream.of(values).filter(Objects::nonNull).min(Double::compare).orElse(null);
    }
}
