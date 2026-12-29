package com.fitcore.api.domain.weight.history;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class ActualFactsTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 3, 15);

    private static ActualSet actual(int daysAgo, String machine, Double kg, Integer reps, Boolean failed,
                                    Boolean pain) {
        return ActualSet.of(TODAY.minusDays(daysAgo), machine, "WORKING", kg, reps, 2.0, failed, null, pain, null, 90);
    }

    private static Map<String, Object> workout(int daysAgo, Object... kgAndReps) {
        List<Map<String, Object>> sets = new ArrayList<>();
        for (int i = 0; i < kgAndReps.length; i += 2) {
            Map<String, Object> set = new LinkedHashMap<>();
            set.put("kg", kgAndReps[i]);
            set.put("reps", kgAndReps[i + 1]);
            set.put("rir", null);
            set.put("rpe", null);
            set.put("failure", false);
            set.put("pain", false);
            set.put("poorForm", false);
            set.put("warmup", false);
            sets.add(set);
        }
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("exerciseId", "30");
        session.put("equipmentId", null);
        session.put("unit", "KG");
        session.put("daysAgo", daysAgo);
        session.put("sets", sets);
        return session;
    }

    private static ActualFacts facts(String unit, List<Map<String, Object>> workouts, ActualSet... actuals) {
        return new ActualFacts("30", unit, workouts, List.of(actuals), TODAY);
    }

    @Test
    void withoutActualsNothingChanges() {
        List<Map<String, Object>> workouts = List.of(workout(1, 60.0, 8), workout(4, 60.0, 8));
        ActualFacts facts = facts("KG", workouts);
        assertThat(facts.history()).isEqualTo(workouts);
        assertThat(facts.doneToday()).isEmpty();
        assertThat(facts.painToday()).isFalse();
        assertThat(facts.restSecMedian()).isNull();
        assertThat(WeightEvidence.forEquipment(workouts, "m1")).isEqualTo(workouts);
        assertThat(WeightEvidence.forEquipment(List.of(), null)).isEmpty();
    }

    /** 문제를 남긴 장비가 확실하지 않은 날에는 무게 없이 표시만 그 장비에 남긴다. */
    @Test
    void anUnmatchedActualOfAWorkoutDayAddsItsFlagsButNoLoad() {
        ActualFacts facts = facts("KG", List.of(workout(2, 60.0, 8, 60.0, 8)),
            actual(2, "m1", 60.0, 8, false, null), actual(2, "m1", 62.5, 4, true, null));

        assertThat(facts.history()).hasSize(2);
        assertThat(facts.history().getFirst()).containsEntry("equipmentId", null);
        assertThat(facts.history().getLast()).containsEntry("equipmentId", "m1").containsEntry("daysAgo", 2);
        assertThat(ActualFacts.sets(facts.history().getLast())).singleElement().satisfies(set -> assertThat(set)
            .containsEntry("failure", true).containsEntry("kg", null).containsEntry("reps", null)
            .containsEntry("warmup", false).containsEntry("limitKg", 62.5));
    }

    @Test
    void oneActualMatchesOneSetAndFillsOnlyWhatTheWorkoutLeftOut() {
        Map<String, Object> stored = workout(2, 60.0, 8, 60.0, 8);
        ActualFacts facts = facts("KG", List.of(stored), actual(2, "m1", 60.0, 8, true, null));

        List<Map<String, Object>> sets = ActualFacts.sets(facts.history().getFirst());
        assertThat(sets).extracting(set -> set.get("failure")).containsExactly(true, false);
        assertThat(sets).extracting(set -> set.get("rir")).containsExactly(2.0, null);
        assertThat(ActualFacts.sets(stored)).allSatisfy(set -> assertThat(set).containsEntry("failure", false));
    }

    /** 단위를 모르는 운동의 kg 이나 맨몸 운동에 적은 kg 은 무엇의 무게인지 알 수 없다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"BODYWEIGHT", "SECONDS"})
    void anUnknownUnitIsNotReadAsKilograms(String unit) {
        ActualFacts facts = facts(unit, List.of(), actual(2, "m1", 60.0, 8, false, true));
        assertThat(facts.recent(List.of())).isEmpty();
        assertThat(facts.history()).singleElement().satisfies(session -> {
            assertThat(session).containsEntry("unit", unit);
            assertThat(ActualFacts.sets(session)).singleElement().satisfies(set -> assertThat(set)
                .containsEntry("kg", null).containsEntry("reps", null).containsEntry("pain", true)
                .doesNotContainKey("limitKg"));
        });
    }

    @Test
    void todaysSetsAreReportedApartUntilTheWorkoutIsSaved() {
        ActualSet set = actual(0, "m1", 60.0, 8, false, null);
        assertThat(facts("KG", List.of(), set).history()).isEmpty();
        assertThat(facts("KG", List.of(), set).doneToday()).singleElement()
            .satisfies(done -> assertThat(done).containsEntry("weightKg", 60.0).containsEntry("equipmentId", "m1"));

        ActualFacts saved = facts("KG", List.of(workout(0, 60.0, 8)), set);
        assertThat(saved.doneToday()).isEmpty();
        assertThat(saved.history()).singleElement().satisfies(session -> assertThat(session)
            .containsEntry("equipmentId", "m1"));
    }

    @Test
    void anOldMachineSessionDoesNotOutrankNewerWorkoutsOnAnUnknownMachine() {
        List<Map<String, Object>> stale = facts("KG", List.of(workout(2, 60.0, 8)),
            actual(40, "m1", 80.0, 8, false, null)).history();
        assertThat(WeightEvidence.forEquipment(stale, "m1")).extracting(session -> session.get("equipmentId"))
            .containsExactly(null, null);

        List<Map<String, Object>> current = facts("KG", List.of(workout(2, 60.0, 8)),
            actual(5, "m1", 80.0, 8, false, null)).history();
        assertThat(WeightEvidence.forEquipment(current, "m1")).extracting(session -> session.get("equipmentId"))
            .containsExactly(null, "m1");
    }

    @Test
    void anotherMachineLeavesOnlyItsPain() {
        List<Map<String, Object>> sessions = facts("KG", List.of(),
            actual(3, "m2", 100.0, 8, true, true), actual(2, "m2", 100.0, 8, true, null)).history();
        assertThat(WeightEvidence.forEquipment(sessions, "m1")).isNotEmpty().allSatisfy(session ->
            assertThat(ActualFacts.sets(session)).singleElement().satisfies(set -> assertThat(set)
                .containsEntry("pain", true).containsEntry("kg", null).containsEntry("warmup", true)
                .containsEntry("failure", false)));
    }

    @Test
    void restIsTheMiddleOfWorkingSetsAndIgnoresImpossibleValues() {
        List<ActualSet> sets = new ArrayList<>();
        for (Integer rest : new Integer[] {60, 90, 180, 0, 3600, null}) {
            sets.add(ActualSet.of(TODAY.minusDays(1), null, null, 60.0, 8, null, null, null, null, null, rest));
        }
        sets.add(ActualSet.of(TODAY.minusDays(1), null, "WARMUP", 20.0, 8, null, null, null, null, null, 10));
        assertThat(facts("KG", List.of(), sets.toArray(ActualSet[]::new)).restSecMedian()).isEqualTo(90);
    }
}
