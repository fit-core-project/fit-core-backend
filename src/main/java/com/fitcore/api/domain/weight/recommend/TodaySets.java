package com.fitcore.api.domain.weight.recommend;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fitcore.api.domain.weight.history.WeightEvidence;
import com.fitcore.api.domain.weight.recommend.WeightRecommendRequest.PreviousSet;

import static com.fitcore.api.domain.weight.recommend.WeightMaps.flag;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.number;
import static com.fitcore.api.domain.weight.recommend.WeightMaps.whole;

/** 요청이 보낸 오늘의 세트와 오늘 이미 남긴 실제 결과를 합친다. 앱은 같은 세트를 두 곳에 모두 보내므로 한 번만 세야 한다. */
final class TodaySets {
    private TodaySets() {
    }

    /**
     * 짝이 맞는 결과는 실패, 자세, 통증 표시만 더한다. 요청에 없는 결과는 요청의 세트보다 앞에 둔다. 엔진은 마지막 세트를 기준으로
     * 삼는데, 방금 한 세트는 요청이 더 잘 안다.
     *
     * @param recorded 기록 패키지의 today. 다른 장비로 한 세트는 무게를 비교할 수 없어 뺀다
     */
    static List<PreviousSet> merge(List<PreviousSet> sent, List<Map<String, Object>> recorded, String equipmentId, String unit) {
        List<PreviousSet> sets = new ArrayList<>(sent);
        List<PreviousSet> missing = new ArrayList<>();
        Set<Integer> paired = new HashSet<>();
        for (Map<String, Object> actual : recorded) {
            if (!WeightEvidence.same(actual, equipmentId)) {
                continue;
            }
            int index = 0;
            while (index < sets.size() && (paired.contains(index) || !same(sets.get(index), actual))) {
                index++;
            }
            if (index == sets.size()) {
                missing.add(new PreviousSet(number(actual, "weightKg"), whole(actual, "reps"), number(actual, "rir"),
                    flag(actual, "failed"), flag(actual, "formIssue"), flag(actual, "pain"), "WORKING",
                    whole(actual, "restSeconds"), null, equipmentId != null && equipmentId.equals(actual.get("equipmentId")) ? unit : null));
            } else {
                paired.add(index);
                sets.set(index, flagged(sets.get(index), actual));
            }
        }
        missing.addAll(sets);
        return List.copyOf(missing);
    }

    /** 결과에 무게나 횟수를 적지 않았으면 적은 것만 비교한다. */
    private static boolean same(PreviousSet set, Map<String, Object> actual) {
        Double kg = number(actual, "weightKg");
        Integer reps = whole(actual, "reps");
        return (set.setType() == null || "WORKING".equalsIgnoreCase(set.setType()))
            && (kg == null || set.weightKg() != null && Math.abs(kg - set.weightKg()) < 0.01)
            && (reps == null || reps.equals(set.reps()));
    }

    private static PreviousSet flagged(PreviousSet set, Map<String, Object> actual) {
        return new PreviousSet(set.weightKg(), set.reps(), set.rir() == null ? number(actual, "rir") : set.rir(),
            Boolean.TRUE.equals(set.failed()) || flag(actual, "failed"),
            Boolean.TRUE.equals(set.formIssue()) || flag(actual, "formIssue"),
            Boolean.TRUE.equals(set.pain()) || flag(actual, "pain"), set.setType(), set.restSeconds(),
            set.stopReason(), set.unit());
    }
}
