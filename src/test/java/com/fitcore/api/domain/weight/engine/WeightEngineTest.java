package com.fitcore.api.domain.weight.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.fitcore.api.domain.weight.engine.WeightEngine.Condition;
import com.fitcore.api.domain.weight.engine.WeightEngine.Constraints;
import com.fitcore.api.domain.weight.engine.WeightEngine.Recommendation;
import com.fitcore.api.domain.weight.engine.WeightEngine.Request;
import com.fitcore.api.domain.weight.engine.WeightEngine.Session;
import com.fitcore.api.domain.weight.engine.WeightEngine.SetLog;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link #decide()} gives the engine a known summary of history, so these rules are tested apart from how history is
 * summarized. The tests that call {@link WeightEngine#recommend} cover both together.
 */
class WeightEngineTest {

    // One plain case: 100 kg, three days ago, on 2.5 kg steps. Each test changes only what it is about.
    private String kind = "OTHER";
    private String unit = "KG";
    private List<Double> available;
    private Double step = 2.5;
    private Double minimum;
    private Double maximum;
    private List<SetLog> today = List.of();
    private Constraints limits;
    private Condition condition;

    private Double reference = 100.0;
    private Double estimatedMax;
    private Integer gapDays = 3;
    private String confidence = "S";
    private boolean twoAtCeiling;
    private boolean recentFailure;
    private boolean poorForm;
    private boolean recentPain;
    private boolean uncertainEffort;
    private int[] targets = {6, 12, 1, 3};

    // progression

    @Test
    void twoSessionsAtTheCeilingEarnOneStep() {
        twoAtCeiling = true;

        Recommendation result = decide();

        assertThat(result.action()).isEqualTo("INCREASE");
        assertThat(result.targetKg()).isEqualTo(102.5);
        assertThat(result.reasons()).containsExactly("TWO_SESSIONS_AT_CEILING");
        assertThat(result.confidence()).isEqualTo("S");
        assertThat(result.unit()).isEqualTo("KG");
        assertThat(List.of(result.repsMin(), result.repsMax(), result.rirMin(), result.rirMax()))
                .containsExactly(6, 12, 1, 3);
        assertThat(result.explanation()).contains("무게를 올리세요", "102.5kg", "6~12회");
    }

    @ParameterizedTest
    @CsvSource({
            "SQUAT, 100, 1.25, 102.5", "SQUAT, 100, 5, 105", "SQUAT, 40, 2.5, 40", "DEADLIFT, 200, 2.5, 205",
            "BENCH, 60, 2.5, 62.5", "BENCH, 40, 2.5, 40", "BENCH, 100, 1, 102",
            "OHP, 40, 1, 41", "OHP, 40, 1.25, 40", "OHP, 100, 2.5, 102.5",
            "OTHER, 50, 2.5, 52.5", "OTHER, 20, 2.5, 20"})
    void aStepOutsideTheLimitsOfTheLiftIsHeld(String kind, double reference, double step, double expected) {
        this.kind = kind;
        this.reference = reference;
        this.step = step;
        twoAtCeiling = true;

        Recommendation result = decide();

        assertThat(result.targetKg()).isEqualTo(expected);
        assertThat(result.action()).isEqualTo(expected > reference ? "INCREASE" : "KEEP");
        assertThat(result.reasons().contains("NO_STEP_IN_RANGE")).isEqualTo(expected == reference);
    }

    @Test
    void theWeightStaysWithoutTwoCleanSessions() {
        assertThat(decide().action()).isEqualTo("KEEP");
        uncertainEffort = true;
        assertThat(decide().reasons()).containsExactly("EFFORT_UNKNOWN");

        twoAtCeiling = true;
        uncertainEffort = false;
        recentFailure = true;
        assertThat(decide().targetKg()).isEqualTo(100);
        recentFailure = false;
        poorForm = true;
        assertThat(decide().targetKg()).isEqualTo(100);
    }

    @Test
    void anIncreaseIsNeverInventedForUnknownEquipment() {
        twoAtCeiling = true;
        step = null;

        Recommendation result = decide();

        assertThat(result.action()).isEqualTo("KEEP");
        assertThat(result.targetKg()).isEqualTo(100);
        assertThat(result.reasons()).contains("NO_EQUIPMENT_GRID");
    }

    @Test
    void onlyListedWeightsAreUsedInAnyOrder() {
        available = List.of(30.0, 10.0, 21.0, 20.0);
        reference = 20.0;
        twoAtCeiling = true;
        assertThat(decide().targetKg()).isEqualTo(21);

        maximum = 20.0;
        assertThat(decide().targetKg()).isEqualTo(20);
    }

    // gaps, today's condition, deload

    @ParameterizedTest
    @CsvSource({
            "7, false, 102.5", "8, false, 95", "14, true, 100", "15, false, 90", "28, true, 95",
            "29, false, 80", "56, true, 90", "57, false, 70", "90, true, 85"})
    void aGapKeepsPartOfTheWeightAndMoreIfTheMusclesKeptWorking(int days, boolean maintained, double expected) {
        gapDays = days;
        condition = new Condition(null, false, false, false, false, maintained, null);
        twoAtCeiling = true;

        assertThat(decide().targetKg()).isEqualTo(expected);
    }

    @Test
    void aRealWeightInsideTheGapRangeIsPreferred() {
        gapDays = 20;
        reference = 82.5; // 90-95% is 74.25-78.375

        assertThat(decide().targetKg()).isEqualTo(75);
        step = null;
        assertThat(decide().targetKg()).isEqualTo(74.5);
    }

    @Test
    void afterNinetyDaysTheWeightIsExploredAgain() {
        gapDays = 91;

        Recommendation result = decide();

        assertThat(result.action()).isEqualTo("EXPLORE");
        assertThat(result.targetKg()).isNull();
        assertThat(result.reasons()).containsExactly("GAP_OVER_90_DAYS");
    }

    @Test
    void reductionsNeverStack() {
        condition = new Condition("LOW", false, false, false, true, false, null);
        twoAtCeiling = true;
        assertThat(decide().targetKg()).isEqualTo(95);

        condition = new Condition("LOW", false, true, false, true, false, null);
        assertThat(decide().targetKg()).isEqualTo(90);

        gapDays = 20;
        Recommendation result = decide();
        assertThat(result.targetKg()).isEqualTo(90);
        assertThat(result.action()).isEqualTo("REDUCE");
        assertThat(result.reasons()).containsExactly("GAP_REDUCTION", "DELOAD", "LOW_READINESS", "FATIGUED");
    }

    @Test
    void aHighReadinessOrLeanMassChangeNeverChangesTheWeight() {
        condition = new Condition("HIGH", false, false, false, false, false, 4.0);

        Recommendation result = decide();

        assertThat(result.targetKg()).isEqualTo(100);
        assertThat(result.reasons()).contains("LEAN_MASS_CONTEXT_ONLY");
    }

    @Test
    void aWeightTooHeavyForNewTargetRepsIsReduced() {
        targets = new int[] {8, 15, 3, 5}; // returning, while 100 kg came from sets of five
        estimatedMax = 100 * (1 + 7 / 30.0);
        assertThat(decide().targetKg()).isEqualTo(90);

        estimatedMax = 100 * (1 + 11 / 30.0);
        assertThat(decide().targetKg()).isEqualTo(100);
    }

    @Test
    void noLighterWeightMeansTheSameWeightAndNeverZero() {
        reference = 2.5;
        condition = new Condition("LOW", false, false, false, false, false, null);

        Recommendation result = decide();

        assertThat(result.targetKg()).isEqualTo(2.5);
        assertThat(result.reasons()).contains("NO_EASIER_WEIGHT");
    }

    // no usable history

    @ParameterizedTest
    @ValueSource(strings = {"B", "C", "D"})
    void otherEquipmentOrExercisesNeverGiveANumber(String confidence) {
        this.confidence = confidence;
        twoAtCeiling = true;

        Recommendation result = decide();

        assertThat(result.action()).isEqualTo("EXPLORE");
        assertThat(result.targetKg()).isNull();
        assertThat(result.confidence()).isEqualTo(confidence);
        assertThat(result.repsMin()).isEqualTo(6);
    }

    @Test
    void anEasyFirstSetGoesUpOneStepOnlyWithKnownReserve() {
        noHistory();
        today = List.of(set(50, 12, 5.0));
        Recommendation easy = decide();
        assertThat(easy.action()).isEqualTo("EXPLORE");
        assertThat(easy.targetKg()).isEqualTo(52.5);

        today = List.of(new SetLog(50.0, 12, null, 5.0, false, false, false, false));
        assertThat(decide().targetKg()).as("RPE 5 is RIR 5").isEqualTo(52.5);

        today = List.of(set(50, 30, null));
        Recommendation unknown = decide();
        assertThat(unknown.action()).isEqualTo("KEEP");
        assertThat(unknown.targetKg()).isEqualTo(50);
        assertThat(unknown.reasons()).containsExactly("EFFORT_UNKNOWN");
    }

    // today's sets

    @Test
    void aSetThatWasTooHardLowersTheNextOne() {
        today = List.of(new SetLog(100.0, 8, null, null, true, false, false, false));
        assertThat(decide().targetKg()).as("failure").isEqualTo(95);

        today = List.of(set(100, 8, 0.0));
        assertThat(decide().targetKg()).as("less reserve than planned").isEqualTo(95);

        today = List.of(new SetLog(100.0, 8, 2.0, null, false, false, true, false));
        assertThat(decide().targetKg()).as("poor form").isEqualTo(95);

        today = List.of(set(100, 3, 0.0)); // 33 / 37 = 89%
        Recommendation farOff = decide();
        assertThat(farOff.targetKg()).as("far too few reps").isEqualTo(87.5);
        assertThat(farOff.action()).isEqualTo("REDUCE");
        assertThat(farOff.reasons()).containsExactly("TODAY_TOO_HARD");
    }

    @Test
    void aSetOnTargetOutweighsTheForecast() {
        gapDays = 40;
        today = List.of(set(90, 8, 2.0));
        assertThat(decide().targetKg()).isEqualTo(90);

        today = List.of(set(90, 8, null));
        assertThat(decide().targetKg()).as("unknown effort keeps the forecast").isEqualTo(80);
    }

    @Test
    void anEasySetDoesNotReplaceTwoSessions() {
        today = List.of(set(100, 12, 6.0));

        assertThat(decide().action()).isEqualTo("KEEP");
        assertThat(decide().targetKg()).isEqualTo(100);
    }

    @Test
    void aLightSetOnTheWayUpKeepsThePlan() {
        today = List.of(set(60, 12, 8.0));
        Recommendation plan = decide();
        assertThat(plan.targetKg()).isEqualTo(100);
        assertThat(plan.action()).isEqualTo("KEEP");

        condition = new Condition(null, false, true, false, false, false, null);
        assertThat(decide().targetKg()).as("still a deload").isEqualTo(90);

        today = List.of(set(60, 8, 2.0));
        assertThat(decide().targetKg()).as("60 kg was enough today").isEqualTo(60);
    }

    @Test
    void aSetWithoutItsWeightBlocksAnIncrease() {
        twoAtCeiling = true;
        today = List.of(new SetLog(null, 3, 0.0, null, true, false, false, false));

        assertThat(decide().targetKg()).isEqualTo(100);
        assertThat(decide().reasons()).containsExactly("TODAY_WEIGHT_UNKNOWN");
    }

    @Test
    void warmupsAreNotWorkSets() {
        today = List.of(new SetLog(40.0, 5, 0.0, null, true, false, false, true));

        assertThat(decide().targetKg()).isEqualTo(100);
    }

    // pain and trainer

    @Test
    void painTodayStopsEvenAgainstTheTrainer() {
        limits = new Constraints(null, null, 100.0, false, false);
        condition = new Condition(null, false, false, true, false, false, null);
        assertThat(decide().action()).isEqualTo("STOP");

        condition = null;
        today = List.of(new SetLog(100.0, 8, 2.0, null, false, true, false, false));
        Recommendation result = decide();
        assertThat(result.action()).isEqualTo("STOP");
        assertThat(result.targetKg()).isNull();
        assertThat(result.repsMin()).isNull();
        assertThat(result.reasons()).containsExactly("PAIN_TODAY");
    }

    @Test
    void recentPainGoesLighterAndOutranksTheTrainersWeight() {
        recentPain = true;
        twoAtCeiling = true;
        assertThat(decide().targetKg()).isEqualTo(90);

        limits = new Constraints(null, null, 80.0, false, false);
        assertThat(decide().targetKg()).isEqualTo(80);

        limits = new Constraints(null, null, 100.0, false, false);
        assertThat(decide().action()).isEqualTo("STOP");
        limits = new Constraints(95.0, null, null, false, false);
        assertThat(decide().action()).isEqualTo("STOP");
    }

    @Test
    void theTrainersWeightOutranksTodayAndHistory() {
        limits = new Constraints(null, null, 110.0, false, false);
        condition = new Condition("LOW", false, false, false, false, false, null);
        Recommendation fixed = decide();
        assertThat(fixed.targetKg()).isEqualTo(110);
        assertThat(fixed.reasons()).containsExactly("TRAINER_FIXED");

        limits = new Constraints(97.5, null, null, false, false);
        assertThat(decide().targetKg()).isEqualTo(97.5);

        limits = new Constraints(null, null, null, false, true);
        assertThat(decide().reasons()).containsExactly("TRAINER_BLOCKED");
    }

    @Test
    void theTrainerLimitsIncreases() {
        twoAtCeiling = true;
        limits = new Constraints(null, null, null, true, false);
        assertThat(decide().reasons()).containsExactly("TRAINER_NO_INCREASE");
        assertThat(decide().targetKg()).isEqualTo(100);
        today = List.of(set(110, 8, 2.0));
        assertThat(decide().targetKg()).as("a heavier set of the lifter's own choice").isEqualTo(100);

        today = List.of();
        limits = new Constraints(null, 101.0, null, false, false);
        assertThat(decide().targetKg()).isEqualTo(100);
        assertThat(decide().reasons()).contains("TRAINER_LIMIT");

        limits = new Constraints(null, 81.0, null, false, false);
        assertThat(decide().targetKg()).isEqualTo(80);
    }

    @Test
    void aTrainersWeightThatTheEquipmentLacksIsNotReplaced() {
        limits = new Constraints(null, null, 41.0, false, false);
        assertThat(decide().reasons()).containsExactly("TRAINER_WEIGHT_UNAVAILABLE");
        limits = new Constraints(41.0, 42.0, null, false, false);
        assertThat(decide().reasons()).containsExactly("TRAINER_LIMIT_UNAVAILABLE");

        step = 1.1; // 3 * 1.1 is 3.3000000000000003 in binary
        limits = new Constraints(null, null, 3.3, false, false);
        assertThat(decide().targetKg()).isEqualTo(3.3);
    }

    @Test
    void equipmentThatStartsTooHeavyIsNotBlamedOnTheTrainer() {
        reference = 8.0;
        minimum = 20.0;
        limits = new Constraints(10.0, null, null, false, false);

        Recommendation result = decide();

        assertThat(result.targetKg()).isNull();
        assertThat(result.reasons()).contains("NO_SUITABLE_WEIGHT");
    }

    // units

    @Test
    void lessAssistanceIsHarder() {
        unit = "ASSIST_KG";
        step = 1.0;
        reference = 40.0;
        twoAtCeiling = true;
        Recommendation up = decide();
        assertThat(up.action()).isEqualTo("INCREASE");
        assertThat(up.targetKg()).isEqualTo(39);
        assertThat(up.explanation()).contains("보조를 줄이세요");

        gapDays = 20;
        Recommendation down = decide();
        assertThat(down.action()).isEqualTo("REDUCE");
        assertThat(down.targetKg()).isEqualTo(44);

        gapDays = 3;
        today = List.of(set(40, 4, 0.0)); // 34 / 37 = 92%
        assertThat(decide().targetKg()).isEqualTo(44);

        today = List.of();
        limits = new Constraints(45.0, null, null, false, false);
        assertThat(decide().targetKg()).as("the trainer wants at least 45 kg of help").isEqualTo(45);
        assertThat(decide().action()).isEqualTo("REDUCE");
    }

    @Test
    void unassistedRepsThatFailGetTheSmallestAssistance() {
        unit = "ASSIST_KG";
        available = List.of(10.0, 5.0);
        noHistory();
        today = List.of(new SetLog(0.0, 3, null, null, true, false, false, false));

        assertThat(decide().targetKg()).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"BODYWEIGHT", "SECONDS"})
    void unloadedExercisesGetNoWeight(String unit) {
        this.unit = unit;
        twoAtCeiling = true;

        Recommendation result = decide();

        assertThat(result.action()).isEqualTo("NO_LOAD");
        assertThat(result.targetKg()).isNull();

        recentPain = true;
        assertThat(decide().explanation()).contains("아프면 바로 멈추세요");
    }

    @Test
    void aPerHandWeightIsNamedPerHand() {
        unit = "PER_HAND_KG";
        reference = 20.0;

        Recommendation result = decide();

        assertThat(result.unit()).isEqualTo("PER_HAND_KG");
        assertThat(result.explanation()).contains("한 손 20kg");
    }

    // every combination keeps the promises that matter most

    @Test
    void everyNumberIsRealAllowedAndNeverAnUnearnedIncrease() {
        minimum = 20.0;
        maximum = 110.0;
        int numbers = 0;
        for (int bits = 0; bits < 1 << 9; bits++) {
            twoAtCeiling = (bits & 1) != 0;
            recentFailure = (bits & 2) != 0;
            recentPain = (bits & 4) != 0;
            uncertainEffort = (bits & 8) != 0;
            condition = new Condition((bits & 16) != 0 ? "LOW" : "HIGH", false, (bits & 32) != 0, false, false,
                    (bits & 64) != 0, null);
            limits = new Constraints(null, 102.0, null, (bits & 128) != 0, false);
            today = (bits & 256) != 0 ? List.of(set(97.5, 12, 9.0)) : List.of();
            for (double weight : new double[] {20, 37.5, 61, 100, 110}) {
                for (int gap : new int[] {0, 10, 25, 50, 80, 120}) {
                    reference = weight;
                    gapDays = gap;
                    Recommendation result = decide();
                    if (result.targetKg() == null) {
                        assertThat(result.action()).isIn("EXPLORE", "STOP");
                        continue;
                    }
                    numbers++;
                    double target = result.targetKg();
                    assertThat(target).isBetween(20.0, 102.0);
                    assertThat((target - 20) % 2.5).isZero();
                    if (result.action().equals("INCREASE")) {
                        assertThat(twoAtCeiling && !recentFailure && !recentPain && gap <= 7).isTrue();
                        assertThat(condition.readiness()).isNotEqualTo("LOW");
                        assertThat(condition.deload() || limits.noIncrease()).isFalse();
                        assertThat(target / weight).isBetween(1.02, 1.05);
                    }
                }
            }
        }
        assertThat(numbers).isGreaterThan(10_000);
    }

    // together with the real history summary

    @Test
    void threeFullSessionsOnTheSameMachineEarnAStep() {
        List<SetLog> full = List.of(set(100, 12, 3.0), set(100, 12, 3.0), set(100, 12, 3.0));

        Recommendation result = WeightEngine.recommend(request("press", "machine-1", List.of(
                session("press", "machine-1", 3, full), session("press", "machine-1", 6, full),
                session("press", "machine-1", 9, full))));

        assertThat(result.action()).isEqualTo("INCREASE");
        assertThat(result.targetKg()).isEqualTo(102.5);
    }

    @Test
    void fullSessionsOfUnknownEffortDoNot() {
        List<SetLog> full = List.of(set(100, 12, null), set(100, 12, null), set(100, 12, null));

        Recommendation result = WeightEngine.recommend(request("press", "machine-1", List.of(
                session("press", "machine-1", 3, full), session("press", "machine-1", 6, full),
                session("press", "machine-1", 9, full))));

        assertThat(result.action()).isEqualTo("KEEP");
        assertThat(result.targetKg()).isEqualTo(100);
    }

    @Test
    void anotherMachineOrExerciseGivesConfidenceButNoNumber() {
        List<SetLog> sets = List.of(set(100, 10, 2.0));

        Recommendation machine = WeightEngine.recommend(
                request("press", "machine-1", List.of(session("press", "machine-2", 3, sets))));
        Recommendation exercise = WeightEngine.recommend(
                request("press", "machine-1", List.of(session("dip", "machine-1", 3, sets))));

        assertThat(machine.confidence()).isEqualTo("B");
        assertThat(exercise.confidence()).isEqualTo("C");
        assertThat(machine.targetKg()).isNull();
        assertThat(exercise.targetKg()).isNull();
    }

    @Test
    void onlyExerciseAndUnitAreNeeded() {
        Recommendation result = WeightEngine.recommend(new Request("press", null, null, null, null, "KG", null, null,
                null, null, null, null, null, null, null));

        assertThat(result.action()).isEqualTo("EXPLORE");
        assertThat(result.confidence()).isEqualTo("D");
        assertThat(result.targetKg()).isNull();
        assertThat(List.of(result.repsMin(), result.repsMax(), result.rirMin(), result.rirMax()))
                .as("the most careful goal").containsExactly(8, 15, 3, 4);
    }

    // validation

    @Test
    void invalidRequestsAreRejected() {
        invalid(null);
        invalid(new Request(" ", null, null, null, null, "KG", null, null, null, null, null, null, null, null, null));
        invalid(new Request("press", null, "BULK", null, null, "KG", null, null, null, null, null, null, null, null, null));
        invalid(new Request("press", null, null, null, "ROW", "KG", null, null, null, null, null, null, null, null, null));
        invalid(new Request("press", null, null, null, null, null, null, null, null, null, null, null, null, null, null));
        invalid(new Request("press", null, null, null, null, "LB", null, null, null, null, null, null, null, null, null));
        invalid(new Request("press", null, null, null, null, "KG", null, null, null, null, 0, null, null, null, null));
        invalidEquipment(Arrays.asList(10.0, null), null, null, null);
        invalidEquipment(List.of(0.0), null, null, null);
        invalidEquipment(null, 0.0, null, null);
        invalidEquipment(null, Double.NaN, null, null);
        invalidEquipment(null, 2.5, 50.0, 40.0);
        invalidEquipment(List.of(10.0), null, 20.0, 30.0);
        invalidEquipment(null, 2.5, null, 2.0);
    }

    @Test
    void invalidLogsAndLimitsAreRejected() {
        invalid(request("press", null, List.of(session("press", null, -1, List.of()))));
        invalid(request("press", null, List.of(new Session("press", null, "PER_HAND_KG", 1, List.of()))));
        invalid(request("press", null, List.of(session("press", null, 1, List.of(set(-1, 5, null))))));
        for (SetLog set : List.of(set(10, -1, null), set(10, 5, 11.0), set(10, 5, Double.NaN),
                new SetLog(10.0, 5, null, -1.0, false, false, false, false))) {
            today = List.of(set);
            assertThatIllegalArgumentException().isThrownBy(this::decide);
        }
        today = List.of();
        for (Constraints wrong : List.of(new Constraints(50.0, 40.0, null, false, false),
                new Constraints(null, 40.0, 50.0, false, false), new Constraints(-1.0, null, null, false, false))) {
            limits = wrong;
            assertThatIllegalArgumentException().isThrownBy(this::decide);
        }
        limits = null;
        condition = new Condition("TIRED", false, false, false, false, false, null);
        assertThatIllegalArgumentException().isThrownBy(this::decide);
    }

    private static void invalid(Request request) {
        assertThatIllegalArgumentException().isThrownBy(() -> WeightEngine.recommend(request));
    }

    private static void invalidEquipment(List<Double> available, Double step, Double minimum, Double maximum) {
        invalid(new Request("press", null, null, null, null, "KG", available, step, minimum, maximum, null, null, null,
                null, null));
    }

    private void noHistory() {
        reference = null;
        gapDays = null;
        confidence = "D";
    }

    private Recommendation decide() {
        Request request = WeightEngine.checked(new Request("press", "machine-1", "HYPERTROPHY", "COMPOUND", kind, unit,
                available, step, minimum, maximum, 3, null, today, limits, condition));
        return WeightEngine.decide(request, new WeightHistory.Evidence(reference, estimatedMax, gapDays, confidence, 5,
                twoAtCeiling, recentFailure, poorForm, recentPain, uncertainEffort), targets);
    }

    private static Request request(String exercise, String equipment, List<Session> history) {
        return new Request(exercise, equipment, "HYPERTROPHY", "COMPOUND", "OTHER", "KG", null, 2.5, null, null, 3,
                history, null, null, null);
    }

    private static Session session(String exercise, String equipment, int daysAgo, List<SetLog> sets) {
        return new Session(exercise, equipment, "KG", daysAgo, sets);
    }

    private static SetLog set(double kg, int reps, Double rir) {
        return new SetLog(kg, reps, rir, null, false, false, false, false);
    }
}
