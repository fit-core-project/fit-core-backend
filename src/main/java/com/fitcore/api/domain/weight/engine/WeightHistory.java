package com.fitcore.api.domain.weight.engine;

import com.fitcore.api.domain.weight.engine.WeightEngine.Condition;
import com.fitcore.api.domain.weight.engine.WeightEngine.Request;
import com.fitcore.api.domain.weight.engine.WeightEngine.Session;
import com.fitcore.api.domain.weight.engine.WeightEngine.SetLog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;

/**
 * 지난 기록이 말해 주는 것만 정리한다. 증량·감량 판단과 입력값 검증은 WeightEngine 이 한다.
 * 모르는 값은 모른다고 남기고, 실제로 든 적 없는 무게를 기준 무게로 올려 잡지 않는다.
 */
final class WeightHistory {

    /**
     * @param referenceKg     목표 반복 범위에 맞는 최근 작업 무게. ASSIST_KG 는 보조 무게라 작을수록 어렵다.
     *                        무게가 없는 단위이거나 다른 기구·비슷한 운동 기록뿐이면 null
     * @param estimatedMaxKg  남은 반복까지 반영한 추정 1RM. 여유를 모르는 세트는 여유 0 으로 보므로 낮게 잡힌다.
     *                        체중을 모르는 ASSIST_KG 는 null
     * @param gapDays         근거로 쓴 기록 중 가장 최근 것이 며칠 전인지. 없으면 null
     * @param confidence      S 같은 기구 기록 충분, A 같은 운동, B 다른 기구, C 비슷한 운동, D 없음
     * @param twoAtCeiling    최근 두 번 모두 계획한 세트 전부가 기준 무게 이상, 반복 상한, 확인된 여유를 채웠는지
     * @param recentFailure   마지막 기록의 작업 세트에 실패가 있는지. poorForm 도 같은 기록을 본다.
     * @param recentPain      마지막 기록이나 그 뒤의 어떤 기록에든 통증이 있는지. 준비 세트도 본다.
     * @param uncertainEffort 최근 두 기록에 RIR 도 RPE 도 없는 작업 세트가 있는지
     */
    record Evidence(Double referenceKg, Double estimatedMaxKg, Integer gapDays, String confidence, int usableSessions,
                    boolean twoAtCeiling, boolean recentFailure, boolean poorForm, boolean recentPain,
                    boolean uncertainEffort) {
    }

    /** 믿을 만한 순서. 앞의 것이 있으면 뒤의 것은 섞지 않는다. */
    private enum Match { SAME_EQUIPMENT, SAME_EXERCISE, OTHER_EQUIPMENT, SIMILAR }

    private record Sample(double value, double weight) {
    }

    /** max 는 추정할 수 없으면 null. */
    private record Summary(Session session, Sample load, Sample max) {
        double signal() {
            return max == null ? load.value() : max.value();
        }
    }

    private static final int RECENT_SESSIONS = 10;
    private static final double[] RECENCY_WEIGHTS = {35, 25, 20, 12, 8};
    private static final int SUFFICIENT_SESSIONS = 3;
    /** 이보다 오래 쉬었으면 쉬기 전 기록은 지금의 근거가 아니다. */
    private static final int LONGEST_BREAK_DAYS = 90;

    /** 추정식이 잘 맞는 반복 수. 이보다 많으면 비중을 줄인다. */
    private static final int INFORMATIVE_REPS = 10;
    /** 여유를 이보다 많이 적어도 추정에는 여기까지만 쓴다. */
    private static final double RELIABLE_RESERVE = 5;
    /** 목표에 맞춘 무게가 실제 무게와 이만큼도 차이 나지 않으면 RIR 기록 오차로 보고 실제 무게를 쓴다. */
    private static final double EFFORT_NOISE = 0.05;

    private static final double OUTLIER_SPREADS = 3 * 1.4826;
    private static final double OUTLIER_RATIO = 0.3;
    /** 기록이 둘뿐이면 어느 쪽이 틀렸는지 알 수 없으므로 두 배 넘게 다를 때만 쉬운 쪽을 믿는다. */
    private static final double PAIR_OUTLIER_RATIO = 0.5;
    /** 보조 무게는 0 에 가까울 수 있어 비율만으로는 작은 변화도 이상값이 된다. */
    private static final double ASSIST_TOLERANCE_KG = 10;

    private WeightHistory() {
    }

    /** repsMin, repsMax, rirMin, rirMax. SECONDS 는 반복이 없어 앞의 둘이 0 이고 여유 범위는 그대로다. */
    static int[] targets(Request request) {
        int[] targets = goalTargets(request);
        Condition condition = request.condition();
        if (condition != null && condition.returning()) {
            targets = new int[]{8, 15, 3, 5};
        }
        if (condition != null && condition.deload()) {
            targets[2] = 4;
            targets[3] = 5;
        }
        if ("SECONDS".equals(request.unit())) {
            targets[0] = 0;
            targets[1] = 0;
        }
        return targets;
    }

    /** 복귀·디로드를 빼고 본 목표. 목표를 모르면 가장 여유 있는 초보자 범위를 쓴다. */
    private static int[] goalTargets(Request request) {
        String goal = request.goal() == null ? "BEGINNER" : request.goal();
        return switch (goal) {
            case "STRENGTH" -> new int[]{3, 6, 2, 3};
            case "HYPERTROPHY" -> "ISOLATION".equals(request.movement())
                ? new int[]{10, 20, 1, 3} : new int[]{6, 12, 1, 3};
            case "ENDURANCE" -> new int[]{15, 25, 2, 4};
            case "BEGINNER" -> new int[]{8, 15, 3, 4};
            default -> throw new IllegalArgumentException("Unknown goal: " + goal);
        };
    }

    static Evidence analyze(Request request) {
        List<Session> history = request.history() == null ? List.of() : request.history().stream()
            .sorted(Comparator.comparingInt(Session::daysAgo)).toList();
        for (Match match : Match.values()) {
            List<Session> sessions = history.stream().filter(session -> match == matchOf(request, session)).toList();
            List<Session> usable = recentBlock(sessions.stream()
                .filter(session -> !usableSets(request, session).isEmpty()).toList());
            if (!usable.isEmpty()) {
                return evidence(request, history, match, sessions, usable);
            }
        }
        return new Evidence(null, null, null, "D", 0, false, lastTime(history, SetLog::failure),
            lastTime(history, SetLog::poorForm), painSince(history, history), true);
    }

    private static Evidence evidence(Request request, List<Session> history, Match match, List<Session> sessions,
                                     List<Session> usable) {
        boolean transferable = match == Match.SAME_EQUIPMENT || match == Match.SAME_EXERCISE;
        List<Session> accepted = usable;
        Double reference = null;
        Double max = null;
        if (transferable && hasLoad(request)) {
            List<Summary> summaries = withoutOutliers(
                usable.stream().map(session -> summary(request, session)).toList(), assisted(request));
            accepted = summaries.stream().map(Summary::session).toList();
            reference = recentMedian(summaries.stream().map(Summary::load).toList(), assisted(request));
            max = assisted(request) ? null : recentMedian(summaries.stream().map(Summary::max).toList(), false);
        }
        String confidence = switch (match) {
            case SAME_EQUIPMENT -> accepted.size() >= SUFFICIENT_SESSIONS ? "S" : "A";
            case SAME_EXERCISE -> "A";
            case OTHER_EQUIPMENT -> "B";
            case SIMILAR -> "C";
        };
        boolean uncertain = usable.stream().limit(2).flatMap(WeightHistory::workSets)
            .anyMatch(set -> reserve(set) == null);
        return new Evidence(reference, max, usable.getFirst().daysAgo(), confidence, accepted.size(),
            transferable && twoAtCeiling(request, sessions, accepted, reference), lastTime(sessions, SetLog::failure),
            lastTime(sessions, SetLog::poorForm), painSince(sessions, history), uncertain);
    }

    /** 단위가 다르면 숫자를 비교할 수 없어 null. 한 손 무게와 전체 무게도 서로 다르다. */
    private static Match matchOf(Request request, Session session) {
        if (!unit(request.unit()).equals(unit(session.unit()))) {
            return null;
        }
        if (!request.exerciseId().equals(session.exerciseId())) {
            return Match.SIMILAR;
        }
        if (request.equipmentId() == null || session.equipmentId() == null) {
            return Match.SAME_EXERCISE;
        }
        return request.equipmentId().equals(session.equipmentId()) ? Match.SAME_EQUIPMENT : Match.OTHER_EQUIPMENT;
    }

    private static String unit(String unit) {
        return unit == null ? "KG" : unit;
    }

    private static boolean assisted(Request request) {
        return "ASSIST_KG".equals(request.unit());
    }

    private static boolean hasLoad(Request request) {
        return !"BODYWEIGHT".equals(request.unit()) && !"SECONDS".equals(request.unit());
    }

    private static List<Session> recentBlock(List<Session> sessions) {
        List<Session> block = new ArrayList<>();
        for (Session session : sessions) {
            if (block.size() == RECENT_SESSIONS
                || !block.isEmpty() && session.daysAgo() - block.getLast().daysAgo() > LONGEST_BREAK_DAYS) {
                break;
            }
            block.add(session);
        }
        return block;
    }

    private static Stream<SetLog> sets(Session session) {
        return session.sets() == null ? Stream.empty() : session.sets().stream();
    }

    private static Stream<SetLog> workSets(Session session) {
        return sets(session).filter(set -> !set.warmup());
    }

    private static List<SetLog> usableSets(Request request, Session session) {
        return workSets(session).filter(set -> usable(request, set)).toList();
    }

    private static boolean usable(Request request, SetLog set) {
        if ("SECONDS".equals(request.unit())) {
            return true;
        }
        if (set.reps() == null || set.reps() < 1) {
            return false;
        }
        if (!hasLoad(request)) {
            return true;
        }
        return set.kg() != null && Double.isFinite(set.kg()) && (assisted(request) ? set.kg() >= 0 : set.kg() > 0);
    }

    /** 확인된 남은 반복 수. 실패했으면 0, RIR 이 없으면 RPE 로, 둘 다 없으면 null. */
    private static Double reserve(SetLog set) {
        if (set.failure()) {
            return 0.0;
        }
        if (set.rir() != null) {
            return set.rir();
        }
        return set.rpe() == null ? null : 10 - set.rpe();
    }

    private static double repsToFailure(SetLog set) {
        Double reserve = reserve(set);
        return set.reps() + (reserve == null ? 0 : Math.min(reserve, RELIABLE_RESERVE));
    }

    private static double estimatedMax(SetLog set) {
        return set.kg() * (1 + repsToFailure(set) / 30);
    }

    /**
     * 이 세트가 목표 반복에 비해 너무 무거웠으면 목표에 맞는 무게로 낮춘다. 가벼웠던 세트는 올리지 않는다.
     * 여유를 모르면 반복 수만 비교한다. 모르는 여유는 증량의 근거도 감량의 근거도 아니다.
     */
    private static double loadForGoal(SetLog set, int[] goal) {
        double needed = goal[0] + (reserve(set) == null ? 0 : goal[2]);
        double supported = estimatedMax(set) / (1 + needed / 30);
        return supported < set.kg() * (1 - EFFORT_NOISE) ? supported : set.kg();
    }

    private static double informativeness(double reps, double limit) {
        return reps <= limit ? 1 : Math.pow(limit / reps, 2);
    }

    /** 복귀·디로드 감량은 엔진이 한 번만 하도록 여기서는 원래 목표에 맞춘다. */
    private static Summary summary(Request request, Session session) {
        List<SetLog> sets = usableSets(request, session);
        int[] goal = goalTargets(request);
        if (assisted(request)) {
            return new Summary(session, sample(sets, SetLog::kg, set -> informativeness(set.reps(), goal[1]), true),
                null);
        }
        return new Summary(session,
            sample(sets, set -> loadForGoal(set, goal), set -> informativeness(set.reps(), goal[1]), false),
            sample(sets, WeightHistory::estimatedMax, set -> informativeness(repsToFailure(set), INFORMATIVE_REPS),
                false));
    }

    private static Sample sample(List<SetLog> sets, ToDoubleFunction<SetLog> value, ToDoubleFunction<SetLog> weight,
                                 boolean assisted) {
        List<Sample> samples = sets.stream()
            .map(set -> new Sample(value.applyAsDouble(set), weight.applyAsDouble(set))).toList();
        return new Sample(median(samples, assisted),
            samples.stream().mapToDouble(Sample::weight).average().orElseThrow());
    }

    private static double recentMedian(List<Sample> newestFirst, boolean assisted) {
        List<Sample> weighted = new ArrayList<>();
        for (int i = 0; i < Math.min(newestFirst.size(), RECENCY_WEIGHTS.length); i++) {
            Sample sample = newestFirst.get(i);
            weighted.add(new Sample(sample.value(), sample.weight() * RECENCY_WEIGHTS[i]));
        }
        return median(weighted, assisted);
    }

    /** 가중 중앙값. 실제 기록 중 하나를 고르며, 딱 절반으로 갈리면 쉬운 쪽을 쓴다. */
    private static double median(List<Sample> samples, boolean assisted) {
        Comparator<Sample> lightestFirst = Comparator.comparingDouble(Sample::value);
        List<Sample> easiestFirst = samples.stream()
            .sorted(assisted ? lightestFirst.reversed() : lightestFirst).toList();
        double half = samples.stream().mapToDouble(Sample::weight).sum() / 2 * (1 - 1e-9);
        double reached = 0;
        for (Sample sample : easiestFirst) {
            reached += sample.weight();
            if (reached >= half) {
                return sample.value();
            }
        }
        return easiestFirst.getLast().value();
    }

    /** 혼자 동떨어진 기록만 뺀다. 바로 앞이나 뒤의 기록과 비슷하면 실제로 달라진 것이므로 남긴다. */
    private static List<Summary> withoutOutliers(List<Summary> summaries, boolean assisted) {
        if (summaries.size() < 2) {
            return summaries;
        }
        double[] signals = summaries.stream().mapToDouble(Summary::signal).toArray();
        if (signals.length == 2) {
            if (close(signals[0], signals[1], PAIR_OUTLIER_RATIO, assisted)) {
                return summaries;
            }
            double easier = assisted ? Math.max(signals[0], signals[1]) : Math.min(signals[0], signals[1]);
            return List.of(summaries.get(signals[0] == easier ? 0 : 1));
        }
        double center = plainMedian(signals, assisted);
        double spread = plainMedian(Arrays.stream(signals).map(signal -> Math.abs(signal - center)).toArray(), false);
        List<Summary> accepted = new ArrayList<>();
        for (int i = 0; i < signals.length; i++) {
            if (Math.abs(signals[i] - center) <= OUTLIER_SPREADS * spread
                || close(signals[i], center, OUTLIER_RATIO, assisted)
                || i > 0 && close(signals[i], signals[i - 1], OUTLIER_RATIO, assisted)
                || i < signals.length - 1 && close(signals[i], signals[i + 1], OUTLIER_RATIO, assisted)) {
                accepted.add(summaries.get(i));
            }
        }
        return accepted;
    }

    private static boolean close(double a, double b, double ratio, boolean assisted) {
        return Math.abs(a - b) <= Math.max(assisted ? ASSIST_TOLERANCE_KG : 0, ratio * Math.max(a, b));
    }

    private static double plainMedian(double[] values, boolean assisted) {
        return median(Arrays.stream(values).mapToObj(value -> new Sample(value, 1)).toList(), assisted);
    }

    private static boolean twoAtCeiling(Request request, List<Session> sessions, List<Session> accepted,
                                        Double reference) {
        int[] targets = targets(request);
        return targets[1] > 0 && sessions.size() >= 2 && sessions.stream().limit(2)
            .allMatch(session -> accepted.contains(session) && atCeiling(request, session, targets, reference));
    }

    /** 계획한 세트 수를 모르면 기록한 작업 세트를 계획으로 본다. */
    private static boolean atCeiling(Request request, Session session, int[] targets, Double reference) {
        List<SetLog> sets = workSets(session).toList();
        int planned = request.plannedSets() == null ? 1 : request.plannedSets();
        return sets.size() >= planned && sets(session).noneMatch(SetLog::pain) && sets.stream().allMatch(set -> {
            Double reserve = reserve(set);
            return usable(request, set) && set.reps() >= targets[1] && reserve != null && reserve >= targets[2]
                && !set.failure() && !set.poorForm()
                && (reference == null || (assisted(request) ? set.kg() <= reference : set.kg() >= reference));
        });
    }

    /** 가장 최근 날의 작업 세트에 해당하는 것이 있는지. */
    private static boolean lastTime(List<Session> newestFirst, Predicate<SetLog> problem) {
        return newestFirst.stream().takeWhile(session -> session.daysAgo() == newestFirst.getFirst().daysAgo())
            .flatMap(WeightHistory::workSets).anyMatch(problem);
    }

    private static boolean painSince(List<Session> basis, List<Session> history) {
        return history.stream().takeWhile(session -> session.daysAgo() <= basis.getFirst().daysAgo())
            .flatMap(WeightHistory::sets).anyMatch(SetLog::pain);
    }
}
