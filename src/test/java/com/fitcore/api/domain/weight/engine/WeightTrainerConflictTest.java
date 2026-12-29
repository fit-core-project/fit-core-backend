package com.fitcore.api.domain.weight.engine;

import com.fitcore.api.domain.weight.engine.WeightEngine.Constraints;
import com.fitcore.api.domain.weight.engine.WeightEngine.Recommendation;
import com.fitcore.api.domain.weight.engine.WeightEngine.Request;
import com.fitcore.api.domain.weight.engine.WeightEngine.Session;
import com.fitcore.api.domain.weight.engine.WeightEngine.SetLog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 트레이너가 정한 무게가 증량 금지나 오늘의 실패·자세와 부딪칠 때. ASSIST_KG 는 숫자가 작을수록 어렵다. */
class WeightTrainerConflictTest {

    // ---- 증량 금지와 부딪치는 경우 ----

    @ParameterizedTest
    @CsvSource({"KG, 60, 70, true", "KG, 60, 70, false", "ASSIST_KG, 30, 20, true", "ASSIST_KG, 30, 20, false"})
    @DisplayName("증량 금지인데 트레이너 무게가 지난 기록보다 어려우면 멈춘다")
    void noIncreaseAgainstHistory(String unit, double usual, double trainer, boolean fixed) {
        Recommendation result = recommend(unit, history(unit, usual), List.of(), limits(unit, trainer, fixed, true));

        assertStopped(result, "TRAINER_NO_INCREASE", "증량을 막아");
    }

    @ParameterizedTest
    @CsvSource({"KG, 60, 70, true", "KG, 60, 70, false", "ASSIST_KG, 30, 20, true", "ASSIST_KG, 30, 20, false"})
    @DisplayName("증량 금지인데 트레이너 무게가 방금 한 세트보다 어려우면 멈춘다")
    void noIncreaseAgainstToday(String unit, double done, double trainer, boolean fixed) {
        Recommendation result = recommend(unit, List.of(), List.of(good(done)), limits(unit, trainer, fixed, true));

        assertStopped(result, "TRAINER_NO_INCREASE", "증량을 막아");
    }

    // ---- 오늘 실패하거나 자세가 무너진 경우 ----

    @ParameterizedTest
    @CsvSource({"KG, 60, 70, true", "KG, 60, 70, false", "ASSIST_KG, 30, 20, true", "ASSIST_KG, 30, 20, false"})
    @DisplayName("오늘 실패했거나 자세가 무너졌으면 트레이너 무게라도 더 어렵게 하지 않는다")
    void badSetToday(String unit, double done, double trainer, boolean fixed) {
        Constraints limits = limits(unit, trainer, fixed, false);

        for (List<Session> history : List.of(List.<Session>of(), history(unit, done))) {
            assertStopped(recommend(unit, history, List.of(failed(done)), limits), "TODAY_FAILURE", "실패한 세트");
            assertStopped(recommend(unit, history, List.of(poorForm(done)), limits), "POOR_FORM", "자세가 흔들");
        }
    }

    @ParameterizedTest
    @CsvSource({"KG, 60, 70, true", "KG, 60, 70, false", "ASSIST_KG, 30, 20, true", "ASSIST_KG, 30, 20, false"})
    @DisplayName("실패한 뒤 다음 세트를 잘 했어도 오늘은 트레이너 무게로 더 어렵게 하지 않는다")
    void earlierFailureToday(String unit, double done, double trainer, boolean fixed) {
        Recommendation result = recommend(unit, List.of(), List.of(failed(done), good(done)),
            limits(unit, trainer, fixed, false));

        assertStopped(result, "TODAY_FAILURE", "실패한 세트");
    }

    @Test
    @DisplayName("여러 이유가 겹치면 모두 남긴다")
    void keepsEveryReason() {
        SetLog both = new SetLog(60.0, 5, null, null, true, false, true, false);

        assertThat(recommend("KG", List.of(), List.of(both), limits("KG", 70, true, true)).reasons())
            .containsExactlyInAnyOrder("TODAY_FAILURE", "POOR_FORM", "TRAINER_NO_INCREASE", "TRAINER_CONFLICT");
    }

    // ---- 그대로 따라야 하는 트레이너 설정 ----

    @ParameterizedTest
    @CsvSource({"KG, 60, 70, true", "KG, 60, 70, false", "ASSIST_KG, 30, 20, true", "ASSIST_KG, 30, 20, false"})
    @DisplayName("부딪치는 것이 없으면 트레이너가 정한 더 어려운 무게를 따른다")
    void trainerMayIncrease(String unit, double usual, double trainer, boolean fixed) {
        Constraints limits = limits(unit, trainer, fixed, false);
        SetLog warmup = new SetLog(usual, 8, null, null, false, false, true, true);

        assertWeight(recommend(unit, history(unit, usual), List.of(), limits), "INCREASE", trainer);
        assertWeight(recommend(unit, List.of(), List.of(good(usual)), limits), "INCREASE", trainer);
        assertWeight(recommend(unit, history(unit, usual), List.of(warmup), limits), "INCREASE", trainer);
    }

    @ParameterizedTest
    @CsvSource({"KG, 60, 50", "ASSIST_KG, 30, 40"})
    @DisplayName("증량 금지여도 같은 무게나 더 쉬운 무게는 그대로 권한다")
    void noIncreaseWithoutConflict(String unit, double usual, double easier) {
        List<Session> history = history(unit, usual);

        assertWeight(recommend(unit, history, List.of(), limits(unit, usual, true, true)), "KEEP", usual);
        assertWeight(recommend(unit, history, List.of(), limits(unit, usual, false, true)), "KEEP", usual);
        assertWeight(recommend(unit, history, List.of(), limits(unit, easier, false, true)), "KEEP", usual);
        assertWeight(recommend(unit, history, List.of(), limits(unit, easier, true, true)), "REDUCE", easier);
    }

    @ParameterizedTest
    @CsvSource({"KG, 60, 50, 55", "ASSIST_KG, 30, 40, 32.5"})
    @DisplayName("오늘 실패했어도 트레이너 무게가 더 어렵지 않으면 그대로 따른다")
    void badSetWithoutConflict(String unit, double done, double easier, double eased) {
        for (SetLog bad : List.of(failed(done), poorForm(done))) {
            assertWeight(recommend(unit, List.of(), List.of(bad), limits(unit, easier, true, false)), "REDUCE", easier);
            assertWeight(recommend(unit, List.of(), List.of(bad), limits(unit, easier, false, false)), "REDUCE", eased);
            assertWeight(recommend(unit, List.of(), List.of(bad), limits(unit, done, true, false)), "KEEP", done);
            assertWeight(recommend(unit, List.of(), List.of(bad), limits(unit, done, false, false)), "KEEP", done);
        }
    }

    @ParameterizedTest
    @CsvSource({"KG, 60", "ASSIST_KG, 30"})
    @DisplayName("비교할 기록이 없으면 증량 금지여도 트레이너가 정한 무게로 시작한다")
    void noIncreaseWithoutBaseline(String unit, double trainer) {
        assertWeight(recommend(unit, List.of(), List.of(), limits(unit, trainer, true, true)), "KEEP", trainer);
        assertWeight(recommend(unit, List.of(), List.of(), limits(unit, trainer, false, true)), "EXPLORE", trainer);
    }

    @ParameterizedTest
    @CsvSource({"KG, 60, 70, true", "KG, 60, 70, false", "ASSIST_KG, 30, 20, true", "ASSIST_KG, 30, 20, false"})
    @DisplayName("통증은 여전히 가장 먼저 본다")
    void painStillComesFirst(String unit, double usual, double trainer, boolean fixed) {
        SetLog hurt = new SetLog(usual, 8, 2.0, null, false, true, false, false);
        List<Session> history = List.of(new Session("press", "machine-1", unit, 2, List.of(hurt)));

        Recommendation result = recommend(unit, history, List.of(), limits(unit, trainer, fixed, true));

        assertThat(result.action()).isEqualTo("STOP");
        assertThat(result.reasons()).contains("PAIN_BEFORE_TRAINER_LIMIT").doesNotContain("TRAINER_CONFLICT");
    }

    // ---- 도우미 ----

    private static void assertStopped(Recommendation result, String reason, String explanation) {
        assertThat(result.action()).isEqualTo("STOP");
        assertThat(result.targetKg()).isNull();
        assertThat(result.reasons()).contains(reason, "TRAINER_CONFLICT");
        assertThat(result.explanation()).contains(explanation, "트레이너와 확인하세요");
    }

    private static void assertWeight(Recommendation result, String action, double kg) {
        assertThat(result.action()).isEqualTo(action);
        assertThat(result.targetKg()).isEqualTo(kg);
        assertThat(result.reasons()).doesNotContain("TRAINER_CONFLICT");
    }

    /** 근비대 6~12회, RIR 1~3, 2.5kg 단위. */
    private static Recommendation recommend(String unit, List<Session> history, List<SetLog> today,
                                            Constraints limits) {
        return WeightEngine.recommend(new Request("press", "machine-1", "HYPERTROPHY", "COMPOUND", "OTHER", unit, null,
            2.5, null, null, 3, history, today, limits, null));
    }

    /** fixed 가 아니면 이보다 쉬운 무게를 막는 범위. 보조는 최대 보조가 그 역할을 한다. */
    private static Constraints limits(String unit, double kg, boolean fixed, boolean noIncrease) {
        if (fixed) {
            return new Constraints(null, null, kg, noIncrease, false);
        }
        return unit.equals("ASSIST_KG") ? new Constraints(null, kg, null, noIncrease, false)
            : new Constraints(kg, null, null, noIncrease, false);
    }

    private static List<Session> history(String unit, double kg) {
        return Stream.of(2, 4, 6)
            .map(day -> new Session("press", "machine-1", unit, day, Collections.nCopies(3, good(kg)))).toList();
    }

    private static SetLog good(double kg) {
        return new SetLog(kg, 8, 2.0, null, false, false, false, false);
    }

    private static SetLog failed(double kg) {
        return new SetLog(kg, 5, null, null, true, false, false, false);
    }

    private static SetLog poorForm(double kg) {
        return new SetLog(kg, 8, 2.0, null, false, false, true, false);
    }
}
