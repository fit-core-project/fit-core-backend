package com.fitcore.api.domain.weight.history;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class HistoryFactsTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 3, 15);
    private static final Exercise BENCH =
        new Exercise("30", "바벨 벤치프레스", "Barbell Bench Press", "chest", "triceps", "BARBELL", "COMPOUND", "chest");
    private static final Exercise MACHINE =
        new Exercise("40", "스미스", "Smith Machine Bench Press", "chest", null, "MACHINE", "COMPOUND", "chest");
    private static final Exercise PUSH_UP =
        new Exercise("47", "푸시업", "Push-up", "chest", null, "BODYWEIGHT", "COMPOUND", "chest");
    private static final Exercise DIP =
        new Exercise("50", "딥스", "Dips", "chest", null, "BODYWEIGHT, MACHINE", "COMPOUND", "chest");
    private static final Exercise BOX_JUMP =
        new Exercise("161", "박스 점프", "Box Jump", "chest", null, "BOX", "PLYOMETRIC", "knees");
    private static final Exercise PINCH =
        new Exercise("140", "플레이트 핀치 홀드", "Plate Pinch Hold", "chest", null, "PLATE", "STATIC", "forearm");
    private static final Exercise PLANK =
        new Exercise("26", "플랭크", "Plank", "abs", null, "BODYWEIGHT", "STATIC", "abs");

    private static SetRow set(String exercise, int daysAgo, String type, Double kg, int reps) {
        return set(exercise, daysAgo, type, kg, reps, false, 90);
    }

    private static SetRow set(String exercise, int daysAgo, String type, Double kg, int reps, boolean failure,
                              Integer rest) {
        return SetRow.of("s" + daysAgo, TODAY.minusDays(daysAgo), exercise, 1, type, "weightReps", kg, reps, 2.0, null,
            failure, rest);
    }

    private static HistoryFacts facts(Exercise exercise, SetRow... rows) {
        return new HistoryFacts(exercise, List.of(BENCH, MACHINE, PUSH_UP, DIP, PINCH), List.of(rows), TODAY);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @ParameterizedTest
    @CsvSource({"working,EFFORT", "WORKING,EFFORT", "failure,EFFORT", "warm-up,WARMUP", "WARMUP,WARMUP", "drop,DROP",
        "drop_set,DROP", "ASSISTED,ASSISTED", "forced,FORCED", "timed,OTHER", "distance,OTHER", "interval,OTHER",
        "something,OTHER", ",OTHER"})
    void everySetTypeHasOneMeaning(String stored, SetRow.Kind kind) {
        SetRow row = set("30", 0, stored, 60.0, 5);
        assertThat(row.kind()).isEqualTo(kind);
        assertThat(row.failure()).isEqualTo("failure".equals(stored));
    }

    @Test
    void valuesOutsideTheInputRangeAreInvalidAndNotRepaired() {
        for (SetRow row : List.of(set("30", 0, "working", 500.5, 5), set("30", 0, "working", -1.0, 5),
            set("30", 0, "working", 60.0, 0), set("30", 0, "working", 60.0, 51),
            SetRow.of("s", TODAY, "30", 0, "working", "weightReps", 60.0, 5, null, null, false, null))) {
            assertThat(row.kind()).isEqualTo(SetRow.Kind.INVALID);
        }
        assertThat(set("30", 0, "working", 500.0, 50).kind()).isEqualTo(SetRow.Kind.EFFORT);
        assertThat(set("30", 0, "working", 0.0, 5).kg()).as("No weight was written").isNull();
        SetRow odd = SetRow.of("s", TODAY, "30", 1, "working", "timeOnly", 60.0, 5, 11.0, -1.0, false, 601);
        assertThat(odd.kind()).isEqualTo(SetRow.Kind.OTHER);
        assertThat(odd.rir()).isNull();
        assertThat(odd.rpe()).isNull();
        assertThat(odd.restSec()).isNull();
    }

    @Test
    void onlyEffortAndMarkedWarmupsReachTheEngine() {
        HistoryFacts facts = facts(BENCH, set("30", 1, "warmup", 40.0, 10), set("30", 1, "working", 80.0, 5),
            set("30", 1, "drop", 60.0, 12), set("30", 1, "assisted", 100.0, 3), set("30", 1, "forced", 105.0, 2),
            set("30", 1, "timed", 20.0, 30), set("30", 1, "working", 900.0, 5), set("30", 1, "working", null, 5));

        Map<String, Object> session = facts.history(Set.of("s1")).getFirst();
        assertThat(session).containsOnlyKeys("exerciseId", "equipmentId", "unit", "daysAgo", "sets")
            .containsEntry("exerciseId", "30").containsEntry("equipmentId", null).containsEntry("unit", "KG")
            .containsEntry("daysAgo", 1);
        List<?> sets = (List<?>) session.get("sets");
        assertThat(sets).hasSize(2).allSatisfy(log -> assertThat(map(log))
            .containsOnlyKeys("kg", "reps", "rir", "rpe", "failure", "pain", "poorForm", "warmup")
            .containsEntry("pain", true).containsEntry("poorForm", false));
        assertThat(map(sets.get(0))).containsEntry("warmup", true).containsEntry("kg", 40.0);
        assertThat(map(sets.get(1))).containsEntry("warmup", false).containsEntry("kg", 80.0).containsEntry("reps", 5);
        assertThat(facts.excludedSets()).isEqualTo(
            Map.of("drop", 1, "assisted", 1, "forced", 1, "other", 2, "invalid", 1));
        assertThat(map(facts.best().get("allTime"))).containsEntry("weightKg", 80.0);
        assertThat(map(map(facts.volume().get("exercise")).get("days7")))
            .as("Warm-up, other and invalid sets are not work").isEqualTo(Map.of("sets", 5, "kg", 1630.0));
    }

    @Test
    void tenFiveAndThreeSessionsAreCountedWithoutWarmupOnlyDays() {
        List<SetRow> rows = new ArrayList<>();
        rows.add(set("30", 0, "warmup", 40.0, 10));
        for (int day = 1; day <= 12; day++) {
            // 3, 2, 1 일 전: 110, 100, 90 kg
            rows.add(set("30", day, "working", day <= 3 ? 80.0 + day * 10 : 50.0 + day, 1, day == 2, day * 10));
        }
        HistoryFacts facts = facts(BENCH, rows.toArray(SetRow[]::new));

        assertThat(facts.history(Set.of())).extracting(session -> session.get("daysAgo"))
            .containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(facts.recent()).hasSize(10).first().isEqualTo(
            Map.of("date", "2026-03-14", "weightKg", 90.0, "reps", 1, "rir", 2.0));
        assertThat(facts.trend()).isEqualTo(Map.of("direction", "DOWN", "changePct", -18.2));
        assertThat(facts.representative()).as("54, 55, 90, 100, 110").containsEntry("weightKg", 90.0)
            .containsEntry("estimatedMaxKg", 93.0).containsEntry("date", "2026-03-14");
        assertThat(facts.failures()).isEqualTo(Map.of("lastSession", 0, "days28", 1));
        assertThat(facts.restSecMedian()).isEqualTo(30);
    }

    @Test
    void aTrendNeedsThreeSessionsAndMoreThanASmallChange() {
        assertThat(facts(BENCH, set("30", 1, "working", 80.0, 5), set("30", 2, "working", 60.0, 5)).trend()).isNull();
        assertThat(facts(BENCH, set("30", 1, "working", 81.6, 5), set("30", 2, "working", 60.0, 5),
            set("30", 3, "working", 80.0, 5)).trend()).isEqualTo(Map.of("direction", "FLAT", "changePct", 2.0));
    }

    @Test
    void windowsIncludeTodayAndEndExactly() {
        HistoryFacts facts = facts(BENCH, set("30", 0, "working", 50.0, 1), set("30", 6, "working", 51.0, 1),
            set("30", 7, "working", 52.0, 1), set("30", 27, "working", 53.0, 1), set("30", 28, "working", 54.0, 1),
            set("30", 89, "working", 55.0, 1), set("30", 90, "working", 56.0, 1), set("30", 364, "working", 57.0, 1),
            set("30", 365, "working", 58.0, 1));

        Map<String, Object> volume = map(facts.volume().get("exercise"));
        assertThat(map(volume.get("days7"))).isEqualTo(Map.of("sets", 2, "kg", 101.0));
        assertThat(map(volume.get("days28"))).isEqualTo(Map.of("sets", 4, "kg", 206.0));
        assertThat(map(facts.best().get("days90"))).containsEntry("weightKg", 55.0);
        assertThat(map(facts.best().get("days365"))).containsEntry("weightKg", 57.0);
        assertThat(map(facts.best().get("allTime"))).containsEntry("weightKg", 58.0);
    }

    @Test
    void muscleGrowthComparesEachExerciseOnlyWithItself() {
        HistoryFacts facts = facts(BENCH,
            set("30", 1, "working", 110.0, 5), set("40", 2, "working", 60.0, 5), set("47", 3, "working", 20.0, 5),
            set("50", 3, "working", 10.0, 5), set("50", 62, "working", 5.0, 5),
            set("30", 60, "working", 100.0, 5), set("40", 61, "working", 50.0, 5), set("47", 62, "working", 5.0, 5),
            set("40", 400, "working", 120.0, 5));

        assertThat(facts.muscle()).as("+10% and +20%; load added to a push-up or a dip is not a maximum")
            .containsEntry("growth90dPct", 15.0).containsEntry("growth365dPct", null)
            .containsEntry("nowVsAllTimePct", 75.0);
        assertThat(facts.history(Set.of())).as("Other exercises never become sessions").hasSize(2);
        assertThat(map(map(facts.volume().get("muscle")).get("days7"))).containsEntry("sets", 4);
        assertThat(facts.sameMuscleMaintained()).isTrue();
        assertThat(facts(BENCH, set("40", 28, "working", 50.0, 5)).sameMuscleMaintained()).isFalse();
        assertThat(facts(BENCH, set("40", 27, "working", 50.0, 5)).sameMuscleMaintained()).isTrue();
        assertThat(facts(BENCH, set("40", 1, "warmup", 50.0, 5)).sameMuscleMaintained()).isFalse();
    }

    @Test
    void theUnitFollowsTheLatestSessionAndUnitsAreNotMixed() {
        HistoryFacts unweighted = facts(DIP, set("50", 1, "working", null, 12), set("50", 2, "working", 10.0, 8),
            set("50", 3, "working", null, 10), set("50", 4, "working", null, 8));
        assertThat(unweighted.unit()).isEqualTo("BODYWEIGHT");
        assertThat(unweighted.history(Set.of())).extracting(session -> session.get("daysAgo")).containsExactly(1, 3, 4);
        assertThat(unweighted.trend()).as("Repetitions").isEqualTo(Map.of("direction", "UP", "changePct", 50.0));
        assertThat(unweighted.representative()).containsEntry("reps", 10).containsEntry("estimatedMaxKg", null);

        for (Exercise exercise : List.of(PUSH_UP, DIP)) {
            HistoryFacts added = facts(exercise, set(exercise.id(), 1, "working", 10.0, 8),
                set(exercise.id(), 2, "working", null, 20));
            assertThat(added.unit()).isEqualTo("KG");
            assertThat(added.history(Set.of())).hasSize(1);
            assertThat(added.recent()).hasSize(1);
            assertThat(added.representative()).as("10 kg on top of the body is not the whole load").isNull();
            assertThat(added.best()).containsEntry("allTime", null);
            assertThat(added.strongest()).isEmpty();
        }

        assertThat(facts(PUSH_UP).unit()).isEqualTo("BODYWEIGHT");
        assertThat(facts(BENCH).unit()).isEqualTo("KG");
        assertThat(facts(Exercise.unknown("my-lift")).unit()).isNull();
        assertThat(facts(Exercise.unknown("my-lift"), set("my-lift", 1, "working", 30.0, 5)).unit()).isEqualTo("KG");
    }

    @Test
    void trainingWithoutAWrittenWeightIsNotAnEmptyHistory() {
        for (Exercise exercise : List.of(BOX_JUMP, BENCH)) {
            HistoryFacts facts = facts(exercise, set(exercise.id(), 1, "working", null, 8),
                set(exercise.id(), 2, "working", null, 8), set(exercise.id(), 3, "working", null, 6));
            assertThat(facts.unit()).isNull();
            assertThat(facts.history(Set.of())).hasSize(3);
            assertThat(facts.recent()).hasSize(3);
            assertThat(facts.recent().getFirst()).containsEntry("weightKg", null).containsEntry("reps", 8);
            assertThat(facts.trend()).isNull();
        }
        assertThat(facts(BOX_JUMP).unit()).isNull();
        HistoryFacts forgotten = facts(BENCH, set("30", 1, "working", null, 5), set("30", 2, "working", 80.0, 5));
        assertThat(forgotten.unit()).as("One session without a weight does not hide the others").isEqualTo("KG");
        assertThat(forgotten.history(Set.of())).hasSize(1);
        assertThat(forgotten.excludedSets()).containsEntry("other", 1);
    }

    @Test
    void aHoldHasNeitherWeightNorRepetitionsForTheEngine() {
        HistoryFacts facts = facts(PLANK, SetRow.of("s", TODAY, "26", 1, "timed", "duration", null, 60, null, null,
            false, null));
        assertThat(facts.unit()).isEqualTo("SECONDS");
        assertThat(map(((List<?>) facts.history(Set.of()).getFirst().get("sets")).getFirst()))
            .containsEntry("kg", null).containsEntry("reps", null);
        assertThat(facts.recent().getFirst()).as("60 seconds are not 60 repetitions")
            .containsEntry("weightKg", null).containsEntry("reps", null);
        assertThat(map(map(facts(BENCH, set("140", 1, "working", 20.0, 30)).volume().get("muscle")).get("days7")))
            .isEqualTo(Map.of("sets", 1, "kg", 0.0));
        assertThat(facts.trend()).isNull();
        assertThat(facts.representative()).isNull();
        assertThat(facts.excludedSets().values()).containsOnly(0);
    }

    @Test
    void noRecordsMeansEmptyOrNullEverywhere() {
        HistoryFacts facts = facts(BENCH);
        assertThat(facts.history(Set.of())).isEmpty();
        assertThat(facts.recent()).isEmpty();
        assertThat(facts.trend()).isNull();
        assertThat(facts.representative()).isNull();
        assertThat(facts.best().values()).containsOnlyNulls();
        assertThat(facts.muscle().values()).containsOnlyNulls();
        assertThat(facts.restSecMedian()).isNull();
        assertThat(facts.failures()).isEqualTo(Map.of("lastSession", 0, "days28", 0));
        assertThat(facts.sameMuscleMaintained()).isFalse();
    }

    @Test
    void painUsesTheSameAreasAsTheRoutineFilter() {
        assertThat(BENCH.loads(Set.of("elbow"))).as("triceps").isTrue();
        assertThat(BENCH.loads(Set.of("가슴"))).as("An area nobody mapped is not guessed").isFalse();
        assertThat(BENCH.loads(Set.of("knees"))).isFalse();
        assertThat(BENCH.loads(Set.of())).isFalse();
        assertThat(Exercise.unknown("x").loads(Set.of("chest"))).isFalse();
    }
}
