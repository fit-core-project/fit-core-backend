package com.fitcore.api.domain.weight.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Recommends the weight of the next set from logged sets only. Pure and stateless: no clock, no I/O.
 *
 * <p>Order of authority: pain, trainer constraints, today's state, history, defaults. A number is only given when it
 * comes from this exercise on comparable equipment, from a set done today, or from the trainer; otherwise
 * {@code targetKg} is null. Several reasons to go lighter never multiply: the largest single cut is used.
 */
public final class WeightEngine {

    private static final Set<String> GOALS = Set.of("STRENGTH", "HYPERTROPHY", "ENDURANCE", "BEGINNER");
    private static final Set<String> MOVEMENTS = Set.of("COMPOUND", "ISOLATION");
    private static final Set<String> KINDS = Set.of("SQUAT", "DEADLIFT", "BENCH", "OHP", "OTHER");
    private static final Set<String> UNITS = Set.of("KG", "PER_HAND_KG", "ASSIST_KG", "BODYWEIGHT", "SECONDS");
    private static final Set<String> UNLOADED = Set.of("BODYWEIGHT", "SECONDS");
    private static final Set<String> READINESS = Set.of("LOW", "NORMAL", "HIGH");
    private static final Set<String> SAME_EXERCISE = Set.of("S", "A");

    private static final int FULL_LOAD_GAP_DAYS = 7;
    private static final int LONGEST_USABLE_GAP_DAYS = 90;

    /** One or two fewer reps in the tank than usual, about 5% by Epley. */
    private static final Share OFF_DAY = new Share(0.95, 0.95);
    /** Deload targets RIR 4-5 instead of 1-3; those three reps are about 10% by Epley. */
    private static final Share DELOAD = new Share(0.90, 0.90);
    private static final Share AFTER_PAIN = new Share(0.90, 0.90);
    /** Differences below this are ordinary noise of a one-rep-max estimate. */
    private static final double ESTIMATE_NOISE = 0.95;
    /** Epley is not informative beyond this many reps to failure. */
    private static final int LONGEST_INFORMATIVE_SET = 12;

    private static final BigDecimal HALF_KILO = new BigDecimal("0.5");
    private static final BigDecimal ABOVE_ZERO = new BigDecimal("0.001");
    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private WeightEngine() {}

    public record Request(String exerciseId, String equipmentId, String goal, String movement, String kind, String unit, List<Double> availableKg, Double stepKg, Double minimumKg, Double maximumKg, Integer plannedSets, List<Session> history, List<SetLog> today, Constraints limits, Condition condition) {}

    public record Session(String exerciseId, String equipmentId, String unit, int daysAgo, List<SetLog> sets) {}

    public record SetLog(Double kg, Integer reps, Double rir, Double rpe, boolean failure, boolean pain, boolean poorForm, boolean warmup) {}

    public record Constraints(Double minKg, Double maxKg, Double fixedKg, boolean noIncrease, boolean blocked) {}

    public record Condition(String readiness, boolean returning, boolean deload, boolean pain, boolean fatigued, boolean sameMuscleMaintained, Double leanMassChangePct) {}

    public record Recommendation(Double targetKg, Integer repsMin, Integer repsMax, Integer rirMin, Integer rirMax, String unit, String confidence, String action, List<String> reasons, String explanation) {}

    /**
     * @throws IllegalArgumentException if the request holds an invalid value
     */
    public static Recommendation recommend(Request request) {
        Request checked = checked(request);
        return decide(checked, WeightHistory.analyze(checked), WeightHistory.targets(checked));
    }

    /** The decision for an already {@link #checked} request, separate from how its history was summarized. */
    static Recommendation decide(Request checked, WeightHistory.Evidence evidence, int[] targets) {
        return new Decision(checked, evidence, targets).make();
    }

    // validation

    /** Rejects invalid values and fills in defaults, so that nothing after this has to deal with a missing one. */
    static Request checked(Request request) {
        require(request != null, "request is required");
        require(filled(request.exerciseId()), "exerciseId is required");
        require(request.equipmentId() == null || filled(request.equipmentId()), "equipmentId must not be blank");
        // Not defaulted: for ASSIST_KG a higher number is easier, so a guess could make the set harder.
        require(request.unit() != null, "unit is required");
        requireOneOf(UNITS, request.unit(), "unit");

        for (Double kg : listOf(request.availableKg())) {
            require(kg != null && Double.isFinite(kg) && kg > 0, "availableKg must be positive");
        }
        require(request.stepKg() == null || Double.isFinite(request.stepKg()) && request.stepKg() > 0,
                "stepKg must be positive");
        requireRange(request.minimumKg(), request.maximumKg(), "minimumKg", "maximumKg");
        require(request.plannedSets() == null || request.plannedSets() > 0, "plannedSets must be positive");

        List<Session> history = new ArrayList<>();
        for (Session session : listOf(request.history())) {
            require(session != null, "a session must not be null");
            require(filled(session.exerciseId()), "a session needs its exerciseId");
            require(session.equipmentId() == null || filled(session.equipmentId()),
                    "a session's equipmentId must not be blank");
            require(request.unit().equals(session.unit()), "every session must be in the unit of the request");
            require(session.daysAgo() >= 0, "daysAgo must not be negative");
            history.add(new Session(session.exerciseId(), session.equipmentId(), session.unit(), session.daysAgo(),
                    checkedSets(session.sets())));
        }
        history.sort(Comparator.comparingInt(Session::daysAgo));

        Request checked = new Request(request.exerciseId(), request.equipmentId(),
                oneOf(GOALS, request.goal(), "goal", "BEGINNER"),
                oneOf(MOVEMENTS, request.movement(), "movement", "COMPOUND"),
                oneOf(KINDS, request.kind(), "kind", "OTHER"),
                request.unit(), List.copyOf(listOf(request.availableKg())), request.stepKg(), request.minimumKg(),
                request.maximumKg(), request.plannedSets(), List.copyOf(history), checkedSets(request.today()),
                checked(request.limits()), checked(request.condition()));
        require(UNLOADED.contains(checked.unit()) || !Weights.of(checked).isEmpty(),
                "the equipment has no weight between minimumKg and maximumKg");
        return checked;
    }

    private static List<SetLog> checkedSets(List<SetLog> sets) {
        for (SetLog set : listOf(sets)) {
            require(set != null, "a set must not be null");
            requireWeight(set.kg(), "kg");
            require(set.reps() == null || set.reps() >= 0, "reps must not be negative");
            requireEffort(set.rir(), "rir");
            requireEffort(set.rpe(), "rpe");
        }
        return List.copyOf(listOf(sets));
    }

    private static Constraints checked(Constraints limits) {
        if (limits == null) {
            return new Constraints(null, null, null, false, false);
        }
        requireRange(limits.minKg(), limits.maxKg(), "minKg", "maxKg");
        Double fixed = limits.fixedKg();
        requireWeight(fixed, "fixedKg");
        require(fixed == null || (limits.minKg() == null || fixed >= limits.minKg())
                && (limits.maxKg() == null || fixed <= limits.maxKg()), "fixedKg must be between minKg and maxKg");
        return limits;
    }

    private static Condition checked(Condition condition) {
        if (condition == null) {
            return new Condition("NORMAL", false, false, false, false, false, null);
        }
        require(condition.leanMassChangePct() == null || Double.isFinite(condition.leanMassChangePct()),
                "leanMassChangePct must be a number");
        return new Condition(oneOf(READINESS, condition.readiness(), "readiness", "NORMAL"), condition.returning(),
                condition.deload(), condition.pain(), condition.fatigued(), condition.sameMuscleMaintained(),
                condition.leanMassChangePct());
    }

    private static <T> List<T> listOf(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static boolean filled(String text) {
        return text != null && !text.isBlank();
    }

    private static String oneOf(Set<String> allowed, String value, String name, String missing) {
        if (value == null) {
            return missing;
        }
        requireOneOf(allowed, value, name);
        return value;
    }

    private static void requireOneOf(Set<String> allowed, String value, String name) {
        require(allowed.contains(value), name + " must be one of " + new TreeSet<>(allowed));
    }

    private static void requireRange(Double min, Double max, String minName, String maxName) {
        requireWeight(min, minName);
        requireWeight(max, maxName);
        require(min == null || max == null || min <= max, minName + " must not exceed " + maxName);
    }

    private static void requireWeight(Double kg, String name) {
        require(kg == null || Double.isFinite(kg) && kg >= 0, name + " must not be negative");
    }

    private static void requireEffort(Double value, String name) {
        require(value == null || value >= 0 && value <= 10, name + " must be between 0 and 10");
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalArgumentException(message);
        }
    }

    // decision

    /** How much of a weight remains after a cut. The ends differ only where the rule itself is a range. */
    private record Share(double low, double high) {}

    /** Allowed size of one step up, as a factor of the current weight. */
    private record Step(double least, double most) {}

    private static final class Decision {

        private final Request request;
        private final Constraints limits;
        private final Condition condition;
        private final WeightHistory.Evidence evidence;
        private final int repsMin;
        private final int repsMax;
        private final int rirMin;
        private final int rirMax;

        private final boolean assist;
        private final Set<String> reasons = new LinkedHashSet<>();
        /** The one sentence that explains the number, replaced whenever something stronger decides. */
        private String why = "";

        private Weights equipment;
        /** What both the equipment and the trainer allow. */
        private Weights allowed;
        /** Weight proven for this exercise, or null if history gives none that may be used. */
        private BigDecimal reference;
        /** What the action compares the target with: the weight of the last set today, else the reference. */
        private BigDecimal from;
        private boolean exploringUp;

        Decision(Request request, WeightHistory.Evidence evidence, int[] targets) {
            this.request = request;
            this.limits = request.limits();
            this.condition = request.condition();
            this.evidence = evidence;
            this.repsMin = targets[0];
            this.repsMax = targets[1];
            this.rirMin = targets[2];
            this.rirMax = targets[3];
            this.assist = request.unit().equals("ASSIST_KG");
        }

        Recommendation make() {
            if (condition.pain() || request.today().stream().anyMatch(SetLog::pain)) {
                return stop("PAIN_TODAY", "통증이 있으면 이 운동을 멈추세요. 통증이 계속되면 전문가와 상의하세요.");
            }
            if (limits.blocked()) {
                return stop("TRAINER_BLOCKED", "트레이너가 이 운동을 막아 두었어요. 트레이너와 먼저 확인하세요.");
            }
            if (evidence.recentPain()) {
                reasons.add("RECENT_PAIN");
            }
            if (request.unit().equals("BODYWEIGHT")) {
                return withoutWeight("NO_LOAD", "NO_EXTERNAL_LOAD", "맨몸 운동이라 무게를 정하지 않아요. " + goal() + care());
            }
            if (request.unit().equals("SECONDS")) {
                return withoutWeight("NO_LOAD", "NO_EXTERNAL_LOAD",
                        "시간으로 하는 운동이라 무게를 정하지 않아요. 자세가 무너지기 전에 멈추세요." + care());
            }

            equipment = Weights.of(request);
            allowed = equipment.within(limits.minKg(), limits.maxKg());
            if (allowed.isEmpty()) {
                return stop("TRAINER_LIMIT_UNAVAILABLE",
                        "트레이너가 정한 범위의 무게가 이 기구에 없어요. 트레이너와 확인하세요.");
            }
            reference = reference();

            BigDecimal afterPain = null;
            if (evidence.recentPain() && reference != null) {
                afterPain = eased(reference, AFTER_PAIN);
                if (afterPain == null) {
                    reasons.add("NO_EASIER_WEIGHT");
                    return stop("RECENT_PAIN", "최근 통증이 있었는데 더 가벼운 무게가 없어요. 트레이너와 확인하세요.");
                }
            }
            if (limits.fixedKg() != null) {
                return trainerWeight(afterPain);
            }
            SetLog last = lastWorkSet();
            if (last == null && reference == null) {
                return explore();
            }
            from = last == null ? reference : kg(last.kg());
            BigDecimal wanted = last == null ? fromHistory() : afterSet(last);
            if (limits.noIncrease() && reference != null && harder(wanted, reference)) {
                wanted = reference;
                hold("TRAINER_NO_INCREASE", "트레이너가 증량을 막아 두었어요.");
            }
            if (afterPain != null && harder(wanted, afterPain)) {
                wanted = afterPain;
                why = "최근 통증이 있었어요.";
            }
            return settle(wanted, afterPain);
        }

        /** History from other equipment or another exercise is never converted: nothing here calibrates it. */
        private BigDecimal reference() {
            boolean usable = SAME_EXERCISE.contains(confidence()) && evidence.referenceKg() != null
                    && evidence.gapDays() != null && evidence.gapDays() <= LONGEST_USABLE_GAP_DAYS;
            return usable ? kg(evidence.referenceKg()) : null;
        }

        private SetLog lastWorkSet() {
            SetLog last = null;
            for (SetLog set : request.today()) {
                if (!set.warmup() && set.kg() != null) {
                    last = set;
                }
            }
            return last;
        }

        // history, before the first set

        private BigDecimal fromHistory() {
            BigDecimal cut = largestCut();
            return cut != null ? cut : progressed();
        }

        /** The lightest weight that any one of today's conditions asks for, or null if none asks for less. */
        private BigDecimal largestCut() {
            BigDecimal cut = null;
            if (evidence.gapDays() > FULL_LOAD_GAP_DAYS) {
                cut = lighter(cut, "GAP_REDUCTION", afterGap(evidence.gapDays()), evidence.gapDays() + "일 쉬었어요.");
            }
            if (condition.deload()) {
                cut = lighter(cut, "DELOAD", DELOAD, "회복 주간이에요.");
            }
            if (condition.readiness().equals("LOW")) {
                cut = lighter(cut, "LOW_READINESS", OFF_DAY, "오늘 컨디션이 낮아요.");
            }
            if (condition.fatigued()) {
                cut = lighter(cut, "FATIGUED", OFF_DAY, "피로가 쌓였어요.");
            }
            double fits = shareForTargetReps();
            if (fits < ESTIMATE_NOISE) {
                cut = lighter(cut, "TOO_HEAVY_FOR_TARGET_REPS", new Share(fits, fits),
                        "지난 무게로는 목표 횟수를 채우기 어려워요.");
            }
            return cut;
        }

        private BigDecimal lighter(BigDecimal cut, String reason, Share share, String sentence) {
            reasons.add(reason);
            BigDecimal eased = eased(reference, share);
            if (eased == null) {
                reasons.add("NO_EASIER_WEIGHT");
                eased = reference;
            }
            if (cut != null && !harder(cut, eased)) {
                return cut;
            }
            why = sentence;
            return eased;
        }

        private static Share afterGap(int days) {
            if (days <= 14) {
                return new Share(0.95, 1.00);
            }
            if (days <= 28) {
                return new Share(0.90, 0.95);
            }
            return days <= 56 ? new Share(0.80, 0.90) : new Share(0.70, 0.85);
        }

        /**
         * Part of the reference weight that still allows the lowest target reps with the lowest target reserve. Matters
         * when the target changed, for example from strength work to returning. Assistance is not a load, so there is
         * no estimate for it. Unknown effort is judged by its reps alone.
         */
        private double shareForTargetReps() {
            int reps = repsMin + (evidence.uncertainEffort() ? 0 : rirMin);
            if (assist || evidence.estimatedMaxKg() == null || reps > LONGEST_INFORMATIVE_SET
                    || reference.signum() == 0) {
                return 1;
            }
            return evidence.estimatedMaxKg() / (1 + reps / 30.0) / reference.doubleValue();
        }

        /** Double progression: one small step after two full sessions, otherwise the same weight. */
        private BigDecimal progressed() {
            boolean clean = true;
            if (evidence.recentFailure()) {
                clean = false;
                hold("RECENT_FAILURE", "최근 실패한 세트가 있었어요.");
            }
            if (evidence.poorForm()) {
                clean = false;
                hold("POOR_FORM", "최근 자세가 흔들렸어요.");
            }
            if (request.today().stream().anyMatch(set -> !set.warmup() && set.kg() == null)) {
                clean = false;
                hold("TODAY_WEIGHT_UNKNOWN", "오늘 한 세트의 무게 기록이 없어 올리지 않아요.");
            }
            if (!clean || evidence.recentPain()) {
                return reference;
            }
            if (!evidence.twoAtCeiling()) {
                if (evidence.uncertainEffort()) {
                    hold("EFFORT_UNKNOWN", "여유 횟수 기록이 부족해 아직 올리지 않아요.");
                } else {
                    hold("CEILING_NOT_REACHED_TWICE", "모든 세트에서 목표 횟수를 두 번 연속 채우면 올려요.");
                }
                return reference;
            }
            if (limits.noIncrease()) {
                hold("TRAINER_NO_INCREASE", "트레이너가 증량을 막아 두었어요.");
                return reference;
            }
            reasons.add("TWO_SESSIONS_AT_CEILING");
            BigDecimal next = oneStepUp(reference);
            if (next == null) {
                return reference;
            }
            why = "두 번 연속 목표 횟수를 여유 있게 채웠어요.";
            return next;
        }

        private void hold(String reason, String sentence) {
            reasons.add(reason);
            why = sentence;
        }

        /** The smallest real step inside the limits of this lift, or null with the reason why there is none. */
        private BigDecimal oneStepUp(BigDecimal from) {
            if (!equipment.known()) {
                hold("NO_EQUIPMENT_GRID", "기구의 무게 단위를 몰라 올릴 무게를 정하지 않아요.");
                return null;
            }
            BigDecimal next = stepIn(allowed, from);
            if (next == null && stepIn(equipment, from) != null) {
                hold("TRAINER_LIMIT", "트레이너가 정한 한도예요.");
            } else if (next == null) {
                hold("NO_STEP_IN_RANGE", "이 기구에는 안전하게 올릴 만한 다음 무게가 없어요.");
            }
            return next;
        }

        private BigDecimal stepIn(Weights weights, BigDecimal from) {
            Step step = switch (request.kind()) {
                case "SQUAT", "DEADLIFT" -> new Step(1.025, 1.05);
                case "OHP" -> new Step(1.01, 1.03);
                default -> new Step(1.02, 1.05);
            };
            BigDecimal next = weights.notEasierThan(scaled(from, step.least()));
            return next != null && harder(next, from) && !harder(next, scaled(from, step.most())) ? next : null;
        }

        // today, after a work set

        /**
         * Adjusts from the set that was just done. A set known to be on target outweighs any forecast from history;
         * otherwise the easier of the two counts, never both.
         */
        private BigDecimal afterSet(SetLog last) {
            Double reserve = last.failure() ? Double.valueOf(0) : reserve(last);
            int needed = repsMin + (reserve == null ? 0 : rirMin);
            double shown = last.reps() == null ? needed : last.reps() + (reserve == null ? 0 : reserve);
            boolean tooFew = shown < needed;
            boolean tooClose = reserve != null && reserve < rirMin;
            if (last.failure() || last.poorForm() || tooFew || tooClose) {
                if (last.poorForm()) {
                    reasons.add("POOR_FORM");
                }
                hold("TODAY_TOO_HARD", "방금 세트가 목표보다 힘들었어요.");
                double share = Math.min(OFF_DAY.high(), (30 + shown) / (30 + needed));
                BigDecimal eased = eased(from, new Share(share, share));
                if (eased == null) {
                    reasons.add("NO_EASIER_WEIGHT");
                }
                return noHarderThanForecast(eased == null ? from : eased);
            }
            if (reserve == null || last.reps() == null) {
                hold("EFFORT_UNKNOWN", "방금 세트의 여유 횟수를 몰라 더 올리지 않아요.");
                return noHarderThanForecast(from);
            }
            if (shown <= repsMax + rirMax) {
                hold("TODAY_ON_TARGET", "방금 세트가 목표에 맞았어요.");
                return from;
            }
            hold("TODAY_TOO_EASY", "방금 세트가 쉬웠어요.");
            if (reference == null) {
                return exploredUp();
            }
            // An easy set changes nothing about the plan, so a light set on the way up does not become the new weight.
            BigDecimal planned = fromHistory();
            if (harder(planned, from)) {
                from = reference;
                return planned;
            }
            why = "방금 세트가 쉬웠지만, 두 번 연속 채운 뒤에 올려요.";
            return from;
        }

        private BigDecimal noHarderThanForecast(BigDecimal wanted) {
            String sentence = why;
            BigDecimal cut = reference == null ? null : largestCut();
            if (cut != null && harder(wanted, cut)) {
                return cut;
            }
            why = sentence;
            return wanted;
        }

        /** Without a known working weight there is nothing to progress from, so an easy set may go up right away. */
        private BigDecimal exploredUp() {
            if (limits.noIncrease()) {
                hold("TRAINER_NO_INCREASE", "트레이너가 증량을 막아 두었어요.");
                return from;
            }
            if (evidence.recentPain() || condition.deload() || condition.fatigued()
                    || condition.readiness().equals("LOW")) {
                hold("NOT_A_DAY_TO_INCREASE", "방금 세트가 쉬웠지만 오늘은 올리지 않아요.");
                return from;
            }
            BigDecimal next = oneStepUp(from);
            exploringUp = next != null;
            return next == null ? from : next;
        }

        /** Reps in reserve as logged, else from RPE, else null. Null is unknown and never counts as headroom. */
        private static Double reserve(SetLog set) {
            if (set.rir() != null) {
                return set.rir();
            }
            return set.rpe() == null ? null : 10 - set.rpe();
        }

        // trainer and equipment

        private Recommendation trainerWeight(BigDecimal afterPain) {
            BigDecimal fixed = kg(limits.fixedKg());
            if (!equipment.has(fixed)) {
                return stop("TRAINER_WEIGHT_UNAVAILABLE",
                        "트레이너가 정한 무게를 이 기구로 맞출 수 없어요. 트레이너와 확인하세요.");
            }
            if (isTooSoonAfterPain(fixed, afterPain)) {
                return painBeforeTrainer();
            }
            SetLog last = lastWorkSet();
            from = last != null ? kg(last.kg()) : reference != null ? reference : fixed;
            if (trainerConflict(from, fixed)) {
                return conflictBeforeTrainer();
            }
            hold("TRAINER_FIXED", "트레이너가 정한 무게예요.");
            return weight(fixed);
        }

        private Recommendation settle(BigDecimal wanted, BigDecimal afterPain) {
            BigDecimal target = allowed.notHarderThan(wanted);
            if (target == null) {
                // Only the trainer may ask for more than wanted, not equipment that happens to start too heavy.
                BigDecimal easiest = easiestForTrainer();
                if (easiest == null || equipment.notHarderThan(wanted) == null
                        && harder(equipment.notEasierThan(wanted), easiest)) {
                    return withoutWeight("EXPLORE", "NO_SUITABLE_WEIGHT",
                            "이 기구의 가장 쉬운 무게도 지금까지 한 무게보다 어려워요. 다른 기구를 쓰거나 트레이너와 확인하세요.");
                }
                target = allowed.notEasierThan(wanted);
                if (isTooSoonAfterPain(target, afterPain)) {
                    return painBeforeTrainer();
                }
                if (trainerConflict(from, target)) {
                    return conflictBeforeTrainer();
                }
                hold("TRAINER_LIMIT", "트레이너가 정한 범위에 맞췄어요.");
            } else if (harder(wanted, target)) {
                BigDecimal onEquipment = equipment.notHarderThan(wanted);
                if (harder(onEquipment, target)) {
                    hold("TRAINER_LIMIT", "트레이너가 정한 범위에 맞췄어요.");
                } else {
                    hold("ROUNDED_TO_EQUIPMENT", "기구에 있는 무게로 맞췄어요.");
                }
            }
            return weight(target);
        }

        private boolean isTooSoonAfterPain(BigDecimal kg, BigDecimal afterPain) {
            return evidence.recentPain() && (afterPain == null || harder(kg, afterPain));
        }

        private Recommendation painBeforeTrainer() {
            return stop("PAIN_BEFORE_TRAINER_LIMIT", "최근 통증이 있어 트레이너가 정한 무게를 권하지 않아요. 트레이너와 확인하세요.");
        }

        /**
         * Whether the trainer's own weight would make the exercise harder although the trainer allows no increase, or
         * although a work set failed or lost its form today.
         */
        private boolean trainerConflict(BigDecimal from, BigDecimal target) {
            return harder(target, from)
                    && (limits.noIncrease() || workedToday(SetLog::failure) || workedToday(SetLog::poorForm));
        }

        private Recommendation conflictBeforeTrainer() {
            String cause = "";
            if (limits.noIncrease()) {
                reasons.add("TRAINER_NO_INCREASE");
                cause = "트레이너가 증량을 막아 두었는데, ";
            }
            if (workedToday(SetLog::poorForm)) {
                reasons.add("POOR_FORM");
                cause = "오늘 자세가 흔들렸는데, ";
            }
            if (workedToday(SetLog::failure)) {
                reasons.add("TODAY_FAILURE");
                cause = "오늘 실패한 세트가 있는데, ";
            }
            return stop("TRAINER_CONFLICT", cause + "트레이너가 정한 무게는 지금 기준보다 더 어려워요. 트레이너와 확인하세요.");
        }

        private boolean workedToday(Predicate<SetLog> problem) {
            return request.today().stream().filter(set -> !set.warmup()).anyMatch(problem);
        }

        /** The limit that keeps the trainer's range from getting easier, or null if there is none. */
        private BigDecimal easiestForTrainer() {
            Double limit = assist ? limits.maxKg() : limits.minKg();
            return limit == null || !assist && limit == 0 ? null : kg(limit);
        }

        private BigDecimal hardestForTrainer() {
            Double limit = assist ? limits.minKg() : limits.maxKg();
            return limit == null || assist && limit == 0 ? null : kg(limit);
        }

        /** Without a usable weight, only the trainer's range can name one. */
        private Recommendation explore() {
            String code = switch (confidence()) {
                case "B" -> "OTHER_EQUIPMENT_ONLY";
                case "C" -> "SIMILAR_EXERCISE_ONLY";
                case "D" -> "NO_HISTORY";
                default -> evidence.gapDays() != null && evidence.gapDays() > LONGEST_USABLE_GAP_DAYS
                        ? "GAP_OVER_90_DAYS" : "NO_USABLE_WEIGHT";
            };
            hold(code, switch (code) {
                case "OTHER_EQUIPMENT_ONLY" -> "다른 기구의 기록만 있어 무게를 옮겨 계산하지 않아요.";
                case "SIMILAR_EXERCISE_ONLY" -> "비슷한 운동의 기록만 있어 무게를 추정하지 않아요.";
                case "NO_HISTORY" -> "이 운동은 아직 기록이 없어요.";
                case "GAP_OVER_90_DAYS" -> "90일 넘게 쉬어 무게를 다시 찾아야 해요.";
                default -> "참고할 수 있는 무게 기록이 없어요.";
            });
            BigDecimal easiest = easiestForTrainer();
            if (easiest != null) {
                if (evidence.recentPain()) {
                    return painBeforeTrainer();
                }
                reasons.add("TRAINER_LIMIT");
                return result("EXPLORE", allowed.notEasierThan(easiest),
                        why + " 트레이너가 정한 범위의 가장 쉬운 무게로 시작하세요: ");
            }
            BigDecimal hardest = hardestForTrainer();
            String limit = "";
            if (hardest != null) {
                reasons.add("TRAINER_LIMIT");
                limit = " 트레이너 한도는 " + label(hardest) + "이에요.";
            }
            String start = assist ? " 보조를 넉넉히 두고 시작해 " : " 가벼운 무게로 시작해 ";
            return result("EXPLORE", null, why + start + "맞는 무게를 찾으세요: " + goal() + limit + care());
        }

        // results

        private Recommendation weight(BigDecimal target) {
            if (harder(target, from)) {
                return exploringUp
                        ? result("EXPLORE", target, why + (assist ? " 보조를 조금 줄여 보세요: " : " 조금 더 무겁게 해 보세요: "))
                        : result("INCREASE", target, why + (assist ? " 보조를 줄이세요: " : " 무게를 올리세요: "));
            }
            if (harder(from, target)) {
                return result("REDUCE", target, why + (assist ? " 보조를 늘리세요: " : " 무게를 낮추세요: "));
            }
            return result("KEEP", target, why + (assist ? " 보조를 유지하세요: " : " 무게를 유지하세요: "));
        }

        private Recommendation stop(String reason, String explanation) {
            return withoutWeight("STOP", reason, explanation);
        }

        private Recommendation withoutWeight(String action, String reason, String explanation) {
            reasons.add(reason);
            return result(action, null, explanation);
        }

        private Recommendation result(String action, BigDecimal target, String explanation) {
            if (condition.leanMassChangePct() != null) {
                reasons.add("LEAN_MASS_CONTEXT_ONLY");
            }
            boolean stop = action.equals("STOP");
            return new Recommendation(target == null ? null : target.doubleValue(),
                    stop ? null : repsMin, stop ? null : repsMax, stop ? null : rirMin, stop ? null : rirMax,
                    request.unit(), confidence(), action, List.copyOf(reasons),
                    target == null ? explanation : explanation + label(target) + ", " + goal());
        }

        private String confidence() {
            return evidence.confidence() == null ? "D" : evidence.confidence();
        }

        private String goal() {
            return repsMin + "~" + repsMax + "회, " + rirMin + "~" + rirMax + "회 더 할 수 있을 때 멈추기.";
        }

        /** For an exercise without a number that could be lowered. */
        private String care() {
            return evidence.recentPain() ? " 최근 통증이 있었으니 아프면 바로 멈추세요." : "";
        }

        private String label(BigDecimal kg) {
            String number = kg.stripTrailingZeros().toPlainString() + "kg";
            return switch (request.unit()) {
                case "PER_HAND_KG" -> "한 손 " + number;
                case "ASSIST_KG" -> "보조 " + number;
                default -> number;
            };
        }

        // arithmetic

        private boolean harder(BigDecimal a, BigDecimal b) {
            return assist ? a.compareTo(b) < 0 : a.compareTo(b) > 0;
        }

        /** Changes the difficulty by a factor: 0.9 is 10% less weight, but 10% more assistance. */
        private BigDecimal scaled(BigDecimal kg, double factor) {
            BigDecimal exact = BigDecimal.valueOf(factor);
            return kg.multiply(assist ? TWO.subtract(exact) : exact);
        }

        /**
         * A real weight inside the share, else the next easier one, else the easiest there is. Null if nothing is
         * easier than {@code from}. Inside a range the lighter end is used unless the same muscles kept working.
         */
        private BigDecimal eased(BigDecimal from, Share share) {
            Weights real = equipment.known() ? equipment : equipment.inHalfKilos();
            if (from.signum() == 0) {
                return assist && equipment.known() ? real.notHarderThan(ABOVE_ZERO) : null;
            }
            BigDecimal low = scaled(from, share.low());
            BigDecimal high = scaled(from, share.high());
            BigDecimal inside = real.notEasierThan(low);
            if (!condition.sameMuscleMaintained() && inside != null && !harder(inside, high)) {
                return inside;
            }
            BigDecimal eased = real.notHarderThan(high);
            if (eased != null) {
                return eased;
            }
            BigDecimal easiest = real.notEasierThan(high);
            return easiest != null && harder(from, easiest) ? easiest : null;
        }

        private static BigDecimal kg(double value) {
            return BigDecimal.valueOf(value);
        }
    }

    // equipment

    /**
     * The weights that can really be loaded: a list, a grid of steps, or unknown, always between two bounds. Decimal
     * arithmetic keeps steps such as 1.1 kg exact.
     */
    private record Weights(NavigableSet<BigDecimal> list, BigDecimal origin, BigDecimal step, BigDecimal min,
                           BigDecimal max, boolean assist, boolean zeroIsReal) {

        static Weights of(Request request) {
            NavigableSet<BigDecimal> list = null;
            if (!request.availableKg().isEmpty()) {
                list = new TreeSet<>();
                for (Double kg : request.availableKg()) {
                    list.add(BigDecimal.valueOf(kg));
                }
            }
            boolean assist = request.unit().equals("ASSIST_KG");
            BigDecimal min = request.minimumKg() == null ? null : BigDecimal.valueOf(request.minimumKg());
            return new Weights(list, min == null ? BigDecimal.ZERO : min,
                    request.stepKg() == null ? null : BigDecimal.valueOf(request.stepKg()), min,
                    request.maximumKg() == null ? null : BigDecimal.valueOf(request.maximumKg()), assist,
                    // A grid that merely starts at zero does not mean that there is an empty machine to lift.
                    assist || min != null);
        }

        Weights within(Double low, Double high) {
            BigDecimal newMin = low == null ? min : BigDecimal.valueOf(low);
            BigDecimal newMax = high == null ? max : BigDecimal.valueOf(high);
            return new Weights(list, origin, step, min == null || newMin.compareTo(min) > 0 ? newMin : min,
                    max == null || newMax.compareTo(max) < 0 ? newMax : max, assist, zeroIsReal);
        }

        /** For a computed cut on unknown equipment: a number that is likely to exist instead of 74.25. */
        Weights inHalfKilos() {
            return new Weights(null, BigDecimal.ZERO, HALF_KILO, min, max, assist, zeroIsReal);
        }

        boolean known() {
            return list != null || step != null;
        }

        boolean isEmpty() {
            return ceiling(zeroIsReal ? BigDecimal.ZERO : ABOVE_ZERO) == null;
        }

        boolean has(BigDecimal kg) {
            BigDecimal found = floor(kg);
            return found != null && found.compareTo(kg) == 0;
        }

        BigDecimal notHarderThan(BigDecimal kg) {
            return assist ? ceiling(kg) : floor(kg);
        }

        BigDecimal notEasierThan(BigDecimal kg) {
            return assist ? floor(kg) : ceiling(kg);
        }

        private BigDecimal floor(BigDecimal kg) {
            BigDecimal top = max == null ? kg : kg.min(max);
            BigDecimal found = top;
            if (list != null) {
                found = list.floor(top);
            } else if (step != null) {
                found = top.compareTo(origin) < 0 ? null : onGrid(top, RoundingMode.FLOOR);
            }
            boolean missing = found == null || min != null && found.compareTo(min) < 0
                    || found.signum() == 0 && kg.signum() > 0 && !zeroIsReal;
            return missing ? null : found;
        }

        private BigDecimal ceiling(BigDecimal kg) {
            BigDecimal bottom = min == null ? kg : kg.max(min);
            BigDecimal found = bottom;
            if (list != null) {
                found = list.ceiling(bottom);
            } else if (step != null) {
                found = onGrid(bottom.max(origin), RoundingMode.CEILING);
            }
            return found == null || max != null && found.compareTo(max) > 0 ? null : found;
        }

        private BigDecimal onGrid(BigDecimal kg, RoundingMode rounding) {
            return origin.add(kg.subtract(origin).divide(step, 0, rounding).multiply(step));
        }
    }
}
