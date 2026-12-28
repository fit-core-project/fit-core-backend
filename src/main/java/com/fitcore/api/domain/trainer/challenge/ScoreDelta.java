package com.fitcore.api.domain.trainer.challenge;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.fitcore.api.domain.trainer.challenge.ChallengeSources.ScoreMeasurement;

/** 같은 기기로 약 4주 간격을 두고 잰 실제 점수 두 개의 차이. 저장하지 않고 조회할 때마다 계산한다. */
record ScoreDelta(int value, LocalDate from, LocalDate to) {
    private static final int TARGET_DAYS = 28;
    private static final int TOLERANCE_DAYS = 7;

    static Optional<ScoreDelta> fourWeeks(List<ScoreMeasurement> measurements, LocalDate today) {
        Map<LocalDate, ScoreMeasurement> byDate = new HashMap<>();
        Set<LocalDate> conflicting = new HashSet<>();
        for (ScoreMeasurement item : measurements) {
            if (item.measuredOn() == null || item.measuredOn().isAfter(today)
                || item.score() < 1 || item.score() > 200
                || item.device() == null || item.device().isBlank()) {
                continue;
            }
            ScoreMeasurement previous = byDate.putIfAbsent(item.measuredOn(), item);
            if (previous != null && !previous.equals(item)) {
                conflicting.add(item.measuredOn());
            }
        }
        // 같은 날 값이 서로 다르면 어느 쪽이 맞는지 알 수 없으므로 그날은 쓰지 않는다.
        conflicting.forEach(byDate::remove);

        return byDate.values().stream()
            .filter(item -> !item.measuredOn().isBefore(today.minusDays(TARGET_DAYS)))
            .max(Comparator.comparing(ScoreMeasurement::measuredOn))
            .flatMap(latest -> byDate.values().stream()
                .filter(item -> item.device().equals(latest.device()))
                .filter(item -> distanceFromTarget(item, latest) <= TOLERANCE_DAYS)
                .min(Comparator.comparingLong((ScoreMeasurement item) -> distanceFromTarget(item, latest))
                    .thenComparing(ScoreMeasurement::measuredOn, Comparator.reverseOrder()))
                .map(base -> new ScoreDelta(latest.score() - base.score(), base.measuredOn(), latest.measuredOn())));
    }

    private static long distanceFromTarget(ScoreMeasurement base, ScoreMeasurement latest) {
        return Math.abs(ChronoUnit.DAYS.between(base.measuredOn(), latest.measuredOn()) - TARGET_DAYS);
    }
}
