package com.fitcore.api.domain.weight.engine;

import com.fitcore.api.domain.weight.engine.WeightEngine.Condition;
import com.fitcore.api.domain.weight.engine.WeightEngine.Request;
import com.fitcore.api.domain.weight.engine.WeightEngine.Session;
import com.fitcore.api.domain.weight.engine.WeightEngine.SetLog;
import com.fitcore.api.domain.weight.engine.WeightHistory.Evidence;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class WeightHistoryTest {

    private static final Condition RETURNING = condition(true, false);
    private static final Condition DELOAD = condition(false, true);

    // ---- 목표 범위 ----

    @ParameterizedTest
    @CsvSource({
        "STRENGTH,    COMPOUND,  3,  6,  2, 3",
        "STRENGTH,    ISOLATION, 3,  6,  2, 3",
        "HYPERTROPHY, COMPOUND,  6,  12, 1, 3",
        "HYPERTROPHY, ISOLATION, 10, 20, 1, 3",
        "ENDURANCE,   COMPOUND,  15, 25, 2, 4",
        "BEGINNER,    ISOLATION, 8,  15, 3, 4",
        ",            ,          8,  15, 3, 4",
    })
    @DisplayName("목표별 반복·RIR 범위, 목표를 모르면 초보자 범위")
    void goalTargets(String goal, String movement, int repsMin, int repsMax, int rirMin, int rirMax) {
        assertThat(targets(goal, movement, "KG", null)).containsExactly(repsMin, repsMax, rirMin, rirMax);
    }

    @Test
    @DisplayName("복귀는 범위 전체를, 디로드는 RIR 만 바꾼다")
    void conditionTargets() {
        assertThat(targets("STRENGTH", "COMPOUND", "KG", RETURNING)).containsExactly(8, 15, 3, 5);
        assertThat(targets("STRENGTH", "COMPOUND", "KG", DELOAD)).containsExactly(3, 6, 4, 5);
        assertThat(targets("STRENGTH", "COMPOUND", "KG", condition(true, true))).containsExactly(8, 15, 4, 5);
    }

    @Test
    @DisplayName("시간 운동은 반복이 없고, 실패까지 하라는 뜻이 되지 않게 RIR 범위는 남는다")
    void secondsTargets() {
        assertThat(targets("HYPERTROPHY", "COMPOUND", "SECONDS", null)).containsExactly(0, 0, 1, 3);
    }

    @Test
    void unknownGoalIsRejected() {
        assertThatThrownBy(() -> targets("POWER", "COMPOUND", "KG", null)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- 기준 무게 ----

    @Test
    @DisplayName("최근 다섯 번을 35/25/20/12/8 로 가중한 중앙값, 여섯 번째부터는 쓰지 않는다")
    void weightedMedianOfRecentFive() {
        // 무거운 쪽부터 35+12 = 47% 라 절반에 못 미치고, 다음 무게에서 넘는다.
        assertThat(analyze(days(70, 60, 65, 70, 60, 80, 80)).referenceKg()).isEqualTo(65);
        // 최근 둘이 같으면 60% 로 과반이다.
        assertThat(analyze(days(70, 70, 60, 60, 60)).referenceKg()).isEqualTo(70);
    }

    @Test
    @DisplayName("입력 순서와 상관없이 최근 기록부터 본다")
    void ordersByDaysAgo() {
        List<Session> sessions = days(70, 70, 60, 60, 60);
        assertThat(analyze(sessions.reversed())).isEqualTo(analyze(sessions));
    }

    @Test
    @DisplayName("열 번보다 오래된 기록은 세지 않는다")
    void usesTenSessions() {
        assertThat(analyze(days(60, 60, 60, 60, 60, 60, 60, 60, 60, 60, 60, 60)).usableSessions()).isEqualTo(10);
    }

    @Test
    @DisplayName("동떨어진 기록 하나는 무겁든 가볍든 버린다")
    void rejectsIsolatedOutlier() {
        for (double typo : new double[]{600, 6}) {
            Evidence evidence = analyze(days(typo, 60, 60, 62.5, 60));
            assertThat(evidence.referenceKg()).isEqualTo(60);
            assertThat(evidence.estimatedMaxKg()).isCloseTo(80, within(0.01));
            assertThat(evidence.usableSessions()).isEqualTo(4);
        }
    }

    @Test
    @DisplayName("최근 여러 번 이어진 감소는 이상값이 아니라 지금 상태다")
    void keepsSustainedDrop() {
        Evidence evidence = analyze(days(50, 50, 50, 100, 100, 100, 100, 100, 100, 100));
        assertThat(evidence.referenceKg()).isEqualTo(50);
        assertThat(evidence.usableSessions()).isEqualTo(10);
    }

    @Test
    @DisplayName("기록이 둘뿐인데 두 배 넘게 다르면 가벼운 쪽을 믿는다")
    void twoContradictingSessions() {
        assertThat(analyze(days(600, 60)).referenceKg()).isEqualTo(60);
        assertThat(analyze(days(60, 600)).referenceKg()).isEqualTo(60);
        assertThat(analyze(days(60, 45)).referenceKg()).isEqualTo(60);
    }

    @Test
    @DisplayName("한 세션 안의 오타 세트 하나가 기준 무게를 바꾸지 않는다")
    void setTypoInsideSession() {
        Session session = session(3, set(60.0, 8, 2.0), set(600.0, 8, 2.0), set(60.0, 8, 2.0));
        assertThat(analyze(List.of(session)).referenceKg()).isEqualTo(60);
    }

    @Test
    @DisplayName("준비 세트와 무게나 반복이 빠진 세트는 쓰지 않는다")
    void ignoresUnusableSets() {
        Session session = session(3, new SetLog(20.0, 10, null, null, false, false, false, true),
            set(null, 8, 2.0), set(100.0, null, 2.0), set(0.0, 8, 2.0), set(60.0, 8, 2.0));
        Evidence evidence = analyze(List.of(session, session(5, set(null, 8, 2.0)), new Session("bench", "rack-1",
            "KG", 7, null)));
        assertThat(evidence.referenceKg()).isEqualTo(60);
        assertThat(evidence.usableSessions()).isEqualTo(1);
    }

    @Test
    @DisplayName("90일 넘게 쉬기 전의 무게는 섞지 않는다")
    void longBreakEndsTheBlock() {
        List<Session> sessions = List.of(session(5, set(60.0, 8, 2.0)), session(200, set(80.0, 8, 2.0)),
            session(203, set(80.0, 8, 2.0)));
        assertThat(analyze(sessions)).extracting(Evidence::referenceKg, Evidence::usableSessions, Evidence::confidence)
            .containsExactly(60.0, 1, "A");
    }

    @Test
    @DisplayName("gapDays 는 근거로 쓴 가장 최근 기록까지의 날 수")
    void gapDays() {
        assertThat(analyze(List.of(session(2, set(null, null, null)), session(20, set(60.0, 8, 2.0)))).gapDays())
            .isEqualTo(20);
    }

    // ---- 노력 보정 ----

    @Test
    @DisplayName("RIR 이 없으면 RPE, 실패는 여유 0, 둘 다 없으면 여유를 더하지 않는다")
    void effortNormalization() {
        assertThat(maxOf(set(100.0, 8, 2.0))).isCloseTo(133.33, within(0.01));
        assertThat(maxOf(new SetLog(100.0, 8, null, 8.0, false, false, false, false))).isCloseTo(133.33, within(0.01));
        assertThat(maxOf(new SetLog(100.0, 8, 2.0, 10.0, false, false, false, false))).isCloseTo(133.33, within(0.01));
        assertThat(maxOf(set(100.0, 8, null))).isCloseTo(126.67, within(0.01));
        assertThat(maxOf(new SetLog(100.0, 8, 3.0, null, true, false, false, false))).isCloseTo(126.67, within(0.01));
    }

    @Test
    @DisplayName("여유를 아주 많이 적어도 추정 1RM 이 따라 커지지 않는다")
    void capsReportedReserve() {
        assertThat(maxOf(set(60.0, 10, 10.0))).isEqualTo(maxOf(set(60.0, 10, 5.0)));
    }

    @Test
    @DisplayName("고반복 기록은 추정 1RM 과 기준 무게에서 비중이 작다")
    void downweightsHighReps() {
        // 최근 두 번은 60% 라 비중을 줄이지 않으면 50kg 이 기준이 된다.
        Evidence highReps = analyze(afterThreeAt80(set(50.0, 30, 0.0)));
        assertThat(highReps.referenceKg()).isEqualTo(80);
        assertThat(highReps.estimatedMaxKg()).isCloseTo(106.67, within(0.01));

        Evidence inRange = analyze(afterThreeAt80(set(50.0, 10, 0.0)));
        assertThat(inRange.referenceKg()).isEqualTo(50);
        assertThat(inRange.estimatedMaxKg()).isCloseTo(66.67, within(0.01));
    }

    private static List<Session> afterThreeAt80(SetLog latest) {
        SetLog usual = set(80.0, 8, 2.0);
        return List.of(session(2, latest), session(4, latest), session(6, usual), session(8, usual), session(10, usual));
    }

    @Test
    @DisplayName("지금 목표에 너무 무거웠던 기록은 낮추고, 가벼웠던 기록은 올리지 않는다")
    void fitsReferenceToGoal() {
        List<Session> heavy = List.of(session(3, set(100.0, 4, 2.0)));
        assertThat(WeightHistory.analyze(request("ENDURANCE", "KG", 3, heavy, null)).referenceKg())
            .isCloseTo(120 / (1 + 17 / 30.0), within(0.01));

        List<Session> light = List.of(session(3, set(60.0, 15, 3.0)));
        assertThat(WeightHistory.analyze(request("STRENGTH", "KG", 3, light, null)).referenceKg()).isEqualTo(60);
    }

    @Test
    @DisplayName("RIR 기록 오차 정도로는 실제로 든 무게를 바꾸지 않고, 모르는 RIR 을 감량 근거로 쓰지 않는다")
    void keepsLiftedLoadWithinNoise() {
        assertThat(analyze(List.of(session(3, set(100.0, 6, 0.0)))).referenceKg()).isEqualTo(100);
        assertThat(analyze(List.of(session(3, set(100.0, 6, null)))).referenceKg()).isEqualTo(100);
    }

    @Test
    @DisplayName("복귀나 디로드는 기준 무게를 미리 낮추지 않는다. 감량은 엔진에서 한 번만 한다")
    void conditionDoesNotReduceReference() {
        List<Session> sessions = List.of(session(3, set(100.0, 6, 1.0)));
        for (Condition condition : List.of(RETURNING, DELOAD)) {
            assertThat(WeightHistory.analyze(request("HYPERTROPHY", "KG", 3, sessions, condition)).referenceKg())
                .isEqualTo(100);
        }
    }

    // ---- 단위 ----

    @Test
    @DisplayName("보조 무게는 작을수록 어렵다. 딱 갈리면 보조가 많은 쪽을 쓰고 1RM 은 만들지 않는다")
    void assistance() {
        Session split = in("ASSIST_KG", 3, set(20.0, 8, 2.0), set(30.0, 8, 2.0));
        Evidence evidence = analyze("ASSIST_KG", List.of(split));
        assertThat(evidence.referenceKg()).isEqualTo(30);
        assertThat(evidence.estimatedMaxKg()).isNull();

        // 40 을 4 로 적은 오타는 어려운 쪽이라 버린다.
        assertThat(analyze("ASSIST_KG", List.of(in("ASSIST_KG", 2, set(4.0, 8, 2.0)),
            in("ASSIST_KG", 4, set(40.0, 8, 2.0)))).referenceKg()).isEqualTo(40);
        assertThat(analyze("ASSIST_KG", List.of(in("ASSIST_KG", 2, set(0.0, 8, 2.0)),
            in("ASSIST_KG", 4, set(5.0, 8, 2.0)), in("ASSIST_KG", 6, set(5.0, 8, 2.0)))).usableSessions())
            .isEqualTo(3);
    }

    @Test
    @DisplayName("보조 운동의 상한 달성은 기준보다 보조를 더 쓰지 않았을 때만 인정한다")
    void assistanceCeiling() {
        SetLog hard = set(20.0, 12, 2.0);
        SetLog easy = set(30.0, 12, 2.0);
        assertThat(analyze("ASSIST_KG", List.of(in("ASSIST_KG", 2, hard, hard, hard),
            in("ASSIST_KG", 5, hard, hard, hard))).twoAtCeiling()).isTrue();
        assertThat(analyze("ASSIST_KG", List.of(in("ASSIST_KG", 2, hard, hard, hard),
            in("ASSIST_KG", 5, easy, easy, easy))).twoAtCeiling()).isFalse();
    }

    @Test
    @DisplayName("맨몸은 적힌 무게가 있어도 기준 무게를 만들지 않고, 상한 달성은 본다")
    void bodyweight() {
        SetLog done = set(70.0, 12, 2.0);
        Evidence evidence = analyze("BODYWEIGHT", List.of(in("BODYWEIGHT", 2, done, done, done),
            in("BODYWEIGHT", 5, done, done, done)));
        assertThat(evidence).isEqualTo(new Evidence(null, null, 2, "A", 2, true, false, false, false, false));
    }

    @Test
    @DisplayName("시간 운동은 반복 상한 0 을 채운 것으로 보지 않는다")
    void seconds() {
        SetLog held = set(null, null, 3.0);
        Evidence evidence = analyze("SECONDS", List.of(in("SECONDS", 2, held, held, held),
            in("SECONDS", 5, held, held, held)));
        assertThat(evidence).isEqualTo(new Evidence(null, null, 2, "A", 2, false, false, false, false, false));
    }

    @Test
    @DisplayName("한 손 무게와 전체 무게 기록은 섞지 않는다")
    void perHandIsNotTotal() {
        List<Session> perHand = List.of(in("PER_HAND_KG", 2, set(30.0, 8, 2.0)));
        assertThat(analyze("PER_HAND_KG", perHand).referenceKg()).isEqualTo(30);
        assertThat(analyze("KG", perHand)).extracting(Evidence::referenceKg, Evidence::confidence)
            .containsExactly(null, "D");
    }

    // ---- 신뢰도 ----

    @Test
    @DisplayName("같은 기구 세 번부터 S, 모자라거나 기구를 모르면 A")
    void sameExerciseConfidence() {
        assertThat(analyze(days(60, 60, 60)).confidence()).isEqualTo("S");
        assertThat(analyze(days(60, 60)).confidence()).isEqualTo("A");

        List<Session> unknown = IntStream.rangeClosed(1, 5)
            .mapToObj(day -> new Session("bench", null, "KG", day, List.of(set(60.0, 8, 2.0)))).toList();
        assertThat(analyze(unknown)).extracting(Evidence::referenceKg, Evidence::confidence)
            .containsExactly(60.0, "A");
    }

    @Test
    @DisplayName("다른 기구나 비슷한 운동 기록에서는 숫자도 증량 근거도 가져오지 않는다")
    void noExtrapolation() {
        SetLog done = set(60.0, 12, 3.0);
        for (List<String> source : List.of(List.of("bench", "smith", "B"), List.of("incline", "rack-1", "C"))) {
            List<Session> sessions = IntStream.of(2, 4, 6).mapToObj(day -> new Session(source.get(0), source.get(1),
                "KG", day, List.of(done, done, done))).toList();
            assertThat(analyze(sessions)).isEqualTo(
                new Evidence(null, null, 2, source.get(2), 3, false, false, false, false, false));
        }
    }

    @Test
    @DisplayName("같은 기구 기록이 하나라도 있으면 다른 기구의 무게를 섞지 않는다")
    void exactEquipmentWins() {
        List<Session> sessions = List.of(new Session("bench", "smith", "KG", 1, List.of(set(90.0, 8, 2.0))),
            new Session("bench", null, "KG", 2, List.of(set(90.0, 8, 2.0))), session(10, set(60.0, 8, 2.0)));
        assertThat(analyze(sessions)).extracting(Evidence::referenceKg, Evidence::gapDays, Evidence::confidence)
            .containsExactly(60.0, 10, "A");
    }

    @Test
    void noHistory() {
        Evidence none = new Evidence(null, null, null, "D", 0, false, false, false, false, true);
        assertThat(analyze(List.of())).isEqualTo(none);
        assertThat(analyze((List<Session>) null)).isEqualTo(none);
    }

    // ---- 이중 점진 ----

    @Test
    @DisplayName("최근 두 번 모두 계획한 세트 전부가 상한과 여유를 채워야 한다")
    void twoSessionsAtCeiling() {
        SetLog done = set(60.0, 12, 1.0);
        assertThat(ceiling(done, done, done)).isTrue();
        assertThat(ceiling(done, done)).as("세트 부족").isFalse();
        assertThat(ceiling(done, done, set(60.0, 11, 1.0))).as("반복 부족").isFalse();
        assertThat(ceiling(done, done, set(60.0, 12, 0.0))).as("여유 부족").isFalse();
        assertThat(ceiling(done, done, set(60.0, 12, null))).as("모르는 여유").isFalse();
        assertThat(ceiling(done, done, new SetLog(60.0, 12, null, 9.0, false, false, false, false))).as("RPE").isTrue();
        assertThat(ceiling(done, done, set(50.0, 12, 1.0))).as("가벼운 세트").isFalse();
        assertThat(ceiling(done, done, new SetLog(60.0, 12, 1.0, null, true, false, false, false))).as("실패").isFalse();
        assertThat(ceiling(done, done, new SetLog(60.0, 12, 1.0, null, false, true, false, false))).as("통증").isFalse();
        assertThat(ceiling(done, done, new SetLog(60.0, 12, 1.0, null, false, false, true, false))).as("자세").isFalse();
        assertThat(ceiling(done, done, done, new SetLog(20.0, 5, null, null, false, true, false, true)))
            .as("준비 세트 통증").isFalse();
    }

    @Test
    @DisplayName("한 번만 채웠거나 기준보다 가벼운 무게로 채운 것은 증량 근거가 아니다")
    void ceilingNeedsBothSessionsAtReference() {
        SetLog done = set(60.0, 12, 2.0);
        assertThat(analyze(List.of(session(2, done, done, done))).twoAtCeiling()).isFalse();

        SetLog lighter = set(50.0, 12, 2.0);
        SetLog usual = set(60.0, 8, 2.0);
        assertThat(analyze(List.of(session(2, lighter, lighter, lighter), session(4, done, done, done),
            session(6, usual, usual, usual), session(8, usual, usual, usual))).twoAtCeiling()).isFalse();
    }

    @Test
    @DisplayName("디로드 중에는 디로드 여유를 채워야 상한 달성이다")
    void ceilingUsesCurrentTargets() {
        SetLog done = set(60.0, 12, 3.0);
        List<Session> sessions = List.of(session(2, done, done, done), session(5, done, done, done));
        assertThat(WeightHistory.analyze(request("HYPERTROPHY", "KG", 3, sessions, null)).twoAtCeiling()).isTrue();
        assertThat(WeightHistory.analyze(request("HYPERTROPHY", "KG", 3, sessions, DELOAD)).twoAtCeiling()).isFalse();
    }

    // ---- 경고 신호 ----

    @Test
    @DisplayName("실패와 자세는 마지막 기록만 본다. 무게가 없어도, 0회 실패여도 센다")
    void lastSessionProblems() {
        SetLog fine = set(60.0, 8, 2.0);
        Session missed = session(2, new SetLog(70.0, 0, null, null, true, false, true, false));
        assertThat(analyze(List.of(missed, session(4, fine))))
            .extracting(Evidence::recentFailure, Evidence::poorForm, Evidence::referenceKg)
            .containsExactly(true, true, 60.0);
        assertThat(analyze(List.of(session(1, fine), missed, session(4, fine))))
            .extracting(Evidence::recentFailure, Evidence::poorForm).containsExactly(false, false);
        assertThat(analyze(List.of(missed)))
            .extracting(Evidence::recentFailure, Evidence::confidence).containsExactly(true, "D");
    }

    @Test
    @DisplayName("통증은 준비 세트와 그 뒤의 다른 기구·비슷한 운동 기록까지 보고, 지나간 통증은 남기지 않는다")
    void recentPain() {
        SetLog fine = set(60.0, 8, 2.0);
        SetLog hurt = new SetLog(null, null, null, null, false, true, false, true);
        assertThat(analyze(List.of(session(2, hurt), session(5, fine))).recentPain()).isTrue();
        assertThat(analyze(List.of(new Session("incline", null, "PER_HAND_KG", 2, List.of(hurt)), session(5, fine)))
            .recentPain()).isTrue();
        assertThat(analyze(List.of(session(2, fine), session(5, hurt),
            new Session("bench", "smith", "KG", 9, List.of(hurt)))).recentPain()).isFalse();
        assertThat(analyze(List.of(session(2, hurt))).recentPain()).isTrue();
    }

    @Test
    @DisplayName("최근 두 기록에 노력 정보가 없는 세트가 있으면 불확실로 표시한다")
    void uncertainEffort() {
        SetLog known = set(60.0, 8, 2.0);
        SetLog unknown = set(60.0, 8, null);
        assertThat(analyze(List.of(session(2, known), session(4, known), session(6, unknown))).uncertainEffort())
            .isFalse();
        assertThat(analyze(List.of(session(2, known), session(4, known, unknown))).uncertainEffort()).isTrue();
    }

    // ---- 도우미 ----

    private static int[] targets(String goal, String movement, String unit, Condition condition) {
        return WeightHistory.targets(new Request("bench", "rack-1", goal, movement, "BENCH", unit, null, null, null,
            null, 3, List.of(), List.of(), null, condition));
    }

    private static Condition condition(boolean returning, boolean deload) {
        return new Condition("NORMAL", returning, deload, false, false, false, null);
    }

    private static Request request(String goal, String unit, Integer plannedSets, List<Session> history,
                                   Condition condition) {
        return new Request("bench", "rack-1", goal, "COMPOUND", "BENCH", unit, null, 2.5, null, null, plannedSets,
            history, List.of(), null, condition);
    }

    /** 근비대 6~12회, RIR 1~3, 세 세트. */
    private static Evidence analyze(String unit, List<Session> history) {
        return WeightHistory.analyze(request("HYPERTROPHY", unit, 3, history, null));
    }

    private static Evidence analyze(List<Session> history) {
        return analyze("KG", history);
    }

    private static double maxOf(SetLog set) {
        return analyze(List.of(session(3, set))).estimatedMaxKg();
    }

    private static boolean ceiling(SetLog... sets) {
        SetLog done = set(60.0, 12, 2.0);
        boolean asLatest = analyze(List.of(session(2, sets), session(5, done, done, done))).twoAtCeiling();
        boolean asPrevious = analyze(List.of(session(2, done, done, done), session(5, sets))).twoAtCeiling();
        assertThat(asLatest).isEqualTo(asPrevious);
        return asLatest;
    }

    private static SetLog set(Double kg, Integer reps, Double rir) {
        return new SetLog(kg, reps, rir, null, false, false, false, false);
    }

    private static Session session(int daysAgo, SetLog... sets) {
        return in("KG", daysAgo, sets);
    }

    private static Session in(String unit, int daysAgo, SetLog... sets) {
        return new Session("bench", "rack-1", unit, daysAgo, Arrays.asList(sets));
    }

    /** 이틀 간격, 최신순. 매번 같은 무게로 8회씩 세 세트, RIR 2. */
    private static List<Session> days(double... kg) {
        return IntStream.range(0, kg.length).mapToObj(i -> new Session("bench", "rack-1", "KG", 2 + 2 * i,
            Collections.nCopies(3, set(kg[i], 8, 2.0)))).toList();
    }
}
