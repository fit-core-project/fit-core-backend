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
 * 넣는다. 트레이너가 상한을 따로 정했으면 고정하지 않은 중량은 그 상한까지 늘 수 있다.
 */
record WeightLimits(Double maxKg, Double fixedKg, boolean deload) {

    /**
     * @param heaviestKg 최근 세션들에서 가장 무거웠던 본 세트. 처방 중량이 없을 때 디로드 비율의 기준이다. 직전 세션만 보면
     *     줄인 무게가 다시 기준이 되어 운동할 때마다 더 가벼워진다
     */
    static WeightLimits of(Map<String, Object> trainer, Double heaviestKg, LocalDate today) {
        Double prescribed = number(trainer, "weightKg");
        // 끝나는 날 없이 비율만 정한 디로드는 트레이너가 지울 때까지 계속된다.
        String until = text(trainer, "deloadUntil");
        boolean deload = until == null ? number(trainer, "deloadPercent") != null
            : !today.isAfter(LocalDate.parse(until));
        Double percent = deload ? number(trainer, "deloadPercent") : null;

        Double deloadCap = null;
        if (percent != null) {
            Double base = prescribed == null ? heaviestKg : prescribed;
            deloadCap = base == null ? null : base * (1 - percent / 100);
        }
        // 비율이 정해진 디로드 기간에는 고정 중량도 줄인다. 고정값으로 넘기면 엔진이 그대로 돌려준다.
        boolean fixed = flag(trainer, "fixed") && prescribed != null && deloadCap == null;
        Double max = number(trainer, "maxWeightKg");
        return new WeightLimits(smallest(max == null && !fixed ? prescribed : max, deloadCap),
            fixed ? prescribed : null, deload);
    }

    private static Double smallest(Double... values) {
        return Stream.of(values).filter(Objects::nonNull).min(Double::compare).orElse(null);
    }
}
