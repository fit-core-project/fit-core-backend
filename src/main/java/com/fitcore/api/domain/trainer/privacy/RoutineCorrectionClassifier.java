package com.fitcore.api.domain.trainer.privacy;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;

/** AI 초안과 확정한 루틴을 비교해 수정 유형만 돌려준다. 비교한 내용은 남기지 않는다. */
final class RoutineCorrectionClassifier {

    private RoutineCorrectionClassifier() {
    }

    static Set<CorrectionType> classify(List<RoutineBlock> before, List<RoutineBlock> after) {
        EnumSet<CorrectionType> types = EnumSet.noneOf(CorrectionType.class);
        Map<String, RoutineBlock> proposed = byExerciseId(before);
        if (proposed.isEmpty() || after == null) {
            return types; // 직접 만든 루틴에는 AI 제안이 없다.
        }
        Map<String, RoutineBlock> chosen = byExerciseId(after);

        List<String> keptInProposed = proposed.keySet().stream().filter(chosen::containsKey).toList();
        List<String> keptInChosen = chosen.keySet().stream().filter(proposed::containsKey).toList();
        int removed = proposed.size() - keptInProposed.size();
        int added = chosen.size() - keptInChosen.size();
        if (removed > 0 && added > 0) types.add(CorrectionType.EXERCISE_REPLACED);
        if (removed > added) types.add(CorrectionType.EXERCISE_REMOVED);
        if (added > removed) types.add(CorrectionType.EXERCISE_ADDED);
        if (!keptInProposed.equals(keptInChosen)) types.add(CorrectionType.ORDER_CHANGED);

        for (String id : keptInProposed) {
            comparePrescriptions(proposed.get(id).getPrescription(), chosen.get(id).getPrescription(), types);
        }
        return types;
    }

    private static void comparePrescriptions(List<Prescription> before, List<Prescription> after,
                                             Set<CorrectionType> types) {
        if (before == null || after == null) {
            return;
        }
        if (before.size() != after.size()) types.add(CorrectionType.SET_COUNT_CHANGED);
        for (int i = 0; i < Math.min(before.size(), after.size()); i++) {
            Prescription old = before.get(i);
            Prescription now = after.get(i);
            if (old == null || now == null) {
                continue;
            }
            if (old.getTargetReps() != now.getTargetReps()) types.add(CorrectionType.REPS_CHANGED);
            if (old.getTargetRestSec() != now.getTargetRestSec()) types.add(CorrectionType.REST_CHANGED);
            if (!sameWeight(old.getTargetWeightKg(), now.getTargetWeightKg())) types.add(CorrectionType.WEIGHT_CHANGED);
        }
    }

    private static boolean sameWeight(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? a == b : a.compareTo(b) == 0;
    }

    private static Map<String, RoutineBlock> byExerciseId(List<RoutineBlock> blocks) {
        Map<String, RoutineBlock> byId = new LinkedHashMap<>();
        if (blocks != null) {
            for (RoutineBlock block : blocks) {
                if (block != null && block.getExerciseId() != null) byId.putIfAbsent(block.getExerciseId(), block);
            }
        }
        return byId;
    }
}
