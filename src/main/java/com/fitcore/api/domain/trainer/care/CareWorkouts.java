package com.fitcore.api.domain.trainer.care;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import com.fitcore.api.domain.trainer.care.CareContract.CareExercise;
import com.fitcore.api.domain.trainer.care.CareContract.CareSet;
import com.fitcore.api.domain.trainer.care.CareContract.CareWorkout;
import com.fitcore.api.domain.trainer.care.CareRecords.Lifted;
import com.fitcore.api.domain.trainer.care.CareRecords.Performed;
import com.fitcore.api.domain.trainer.care.CareRecords.Workout;

/**
 * 공유한 운동을 화면 모양으로 바꾸고, 같은 종목의 바로 앞 기록을 붙인다.
 *
 * <p>종목 번호가 정확히 같고 양쪽의 kg 이 같은 뜻일 때만 붙인다. 이름이 같거나 비슷한 것은 근거로 쓰지 않는다. 바로 앞 기록을 견줄 수
 * 없으면 더 오래된 기록으로 건너뛰지 않고 모른다고 한다.
 */
final class CareWorkouts {
    private static final String EXACT = "EXACT";
    private static final String UNKNOWN = "UNKNOWN";
    private static final String WARMUP = "warmup";
    private static final Set<String> WORK_SETS = Set.of("working", "failure");
    private static final Set<String> COMPARABLE_SETS = Set.of("working", "failure", WARMUP, "drop");
    private static final BigDecimal MAX_WEIGHT_KG = BigDecimal.valueOf(500);
    private static final int MAX_REPS = 50;

    /** 종목 번호별로 날짜마다 한 것. */
    private final Map<Long, TreeMap<LocalDate, List<Performed>>> history = new HashMap<>();
    private final List<Workout> workouts;

    /** @param workouts 지금 공유 중인 운동 전부. 보여 줄 기간보다 앞선 기록도 비교에는 쓴다. */
    CareWorkouts(List<Workout> workouts) {
        this.workouts = workouts;
        workouts.forEach(workout -> workout.exercises().stream().filter(exercise -> exercise.id() != null)
            .forEach(exercise -> history.computeIfAbsent(exercise.id(), id -> new TreeMap<>())
                .computeIfAbsent(workout.date(), date -> new ArrayList<>()).add(exercise)));
    }

    /** from 부터의 운동, 최근 것부터. */
    List<CareWorkout> since(LocalDate from) {
        return workouts.stream().filter(workout -> !workout.date().isBefore(from))
            .sorted(Comparator.comparing(Workout::date).reversed().thenComparing(Workout::shareId))
            .map(workout -> new CareWorkout(workout.date().toString(), workout.shareId(), workout.minutes(),
                workout.exercises().stream().map(exercise -> view(workout.date(), exercise)).toList()))
            .toList();
    }

    private CareExercise view(LocalDate date, Performed exercise) {
        Optional<Map.Entry<LocalDate, Performed>> previous = previous(date, exercise);
        return new CareExercise(exercise.name(),
            exercise.sets().stream().anyMatch(CareWorkouts::weighed) ? "kg" : null, sets(exercise),
            previous.map(each -> each.getKey().toString()).orElse(null),
            previous.map(each -> sets(each.getValue())).orElse(List.of()),
            previous.isPresent() ? EXACT : UNKNOWN);
    }

    /** 하루에 같은 종목을 두 번 적었으면 어느 쪽과 견줘야 하는지 알 수 없어 비교하지 않는다. */
    private Optional<Map.Entry<LocalDate, Performed>> previous(LocalDate date, Performed exercise) {
        if (exercise.id() == null || !comparable(exercise)) return Optional.empty();
        TreeMap<LocalDate, List<Performed>> days = history.get(exercise.id());
        Map.Entry<LocalDate, List<Performed>> before = days.lowerEntry(date);
        if (days.get(date).size() != 1 || before == null || before.getValue().size() != 1) return Optional.empty();
        Performed other = before.getValue().getFirst();
        return comparable(other) && warmedUp(exercise) == warmedUp(other)
            ? Optional.of(Map.entry(before.getKey(), other)) : Optional.empty();
    }

    private static boolean comparable(Performed exercise) {
        return exercise.wholeWeight() && exercise.sets().stream().allMatch(CareWorkouts::measured)
            && exercise.sets().stream().anyMatch(set -> WORK_SETS.contains(CareCatalog.key(set.type())));
    }

    /** 비어 있거나 0 인 무게는 0kg 이 아니라 모르는 값이고, 무게와 횟수로 적지 않은 세트는 견줄 수 없다. */
    private static boolean measured(Lifted set) {
        return set.index() >= 1 && COMPARABLE_SETS.contains(CareCatalog.key(set.type()))
            && "weightreps".equals(CareCatalog.key(set.mode())) && weighed(set)
            && set.weightKg().compareTo(MAX_WEIGHT_KG) <= 0 && set.reps() > 0 && set.reps() <= MAX_REPS;
    }

    private static boolean warmedUp(Performed exercise) {
        return exercise.sets().stream().anyMatch(set -> WARMUP.equals(CareCatalog.key(set.type())));
    }

    private static boolean weighed(Lifted set) {
        return set.weightKg() != null && set.weightKg().signum() > 0;
    }

    private static List<CareSet> sets(Performed exercise) {
        return exercise.sets().stream().map(set -> new CareSet(weighed(set) ? set.weightKg() : null,
            set.reps() > 0 ? set.reps() : null, set.approvedType())).toList();
    }
}
