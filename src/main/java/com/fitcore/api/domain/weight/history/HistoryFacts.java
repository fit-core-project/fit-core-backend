package com.fitcore.api.domain.weight.history;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 세트 기록만으로 정해지는 값. DB 와 시계를 쓰지 않아 같은 입력이면 결과가 같다.
 *
 * <p>rows 는 같은 부위의 모든 세트이고 최근 세션이 앞이다. 다른 운동의 세트는 부위 값에만 쓴다.
 */
final class HistoryFacts {
    static final int DAYS_WEEK = 7;
    static final int DAYS_MONTH = 28;
    static final int DAYS_QUARTER = 90;
    static final int DAYS_YEAR = 365;

    private static final int SESSIONS = 10;
    private static final int REPRESENTATIVE_SESSIONS = 5;
    private static final int TREND_SESSIONS = 3;
    /** 이보다 작은 변화는 한두 번 더 든 정도라 추세로 보지 않는다. */
    private static final double FLAT_PCT = 2.5;

    private record Session(LocalDate date, List<SetRow> sets) {
    }

    private final Exercise exercise;
    private final LocalDate today;
    private final List<SetRow> rows;
    private final List<SetRow> own;
    /** 추정 1RM 을 계산할 수 있는 운동. 버티는 운동과 맨몸으로도 하는 운동은 빠진다. */
    private final Set<String> comparable;
    private final Set<String> timed;
    private final String unit;
    private final Map<String, Session> sessions;

    HistoryFacts(Exercise exercise, Collection<Exercise> sameMuscle, List<SetRow> rows, LocalDate today) {
        this.exercise = exercise;
        this.today = today;
        this.rows = rows;
        this.own = rows.stream().filter(row -> row.exerciseId().equals(exercise.id())).toList();
        this.comparable = Stream.concat(Stream.of(exercise), sameMuscle.stream())
            .filter(other -> !other.timed() && !other.usesBodyweight()).map(Exercise::id).collect(Collectors.toSet());
        this.timed = Stream.concat(Stream.of(exercise), sameMuscle.stream())
            .filter(Exercise::timed).map(Exercise::id).collect(Collectors.toSet());
        this.unit = findUnit();
        this.sessions = findSessions();
    }

    /**
     * 맨몸으로도 하는 운동은 가장 최근 세션에 무게를 적었는지로 정한다. 다른 운동은 무게를 한 번도 적지 않았으면 단위를 모르는
     * 것으로 둔다. kg 으로 보면 무게 없는 세트가 모두 빠져 운동한 적이 없는 것처럼 보인다.
     */
    private String findUnit() {
        if (exercise.timed()) {
            return "SECONDS";
        }
        List<SetRow> efforts = own.stream().filter(SetRow::effort).toList();
        if (exercise.usesBodyweight()) {
            return efforts.stream().anyMatch(row -> row.kg() != null
                && row.sessionId().equals(efforts.getFirst().sessionId())) ? "KG" : "BODYWEIGHT";
        }
        return efforts.isEmpty() ? exercise.takesWeight() ? "KG" : null
            : efforts.stream().anyMatch(row -> row.kg() != null) ? "KG" : null;
    }

    /** 준비 세트만 한 날은 한 번으로 세지 않는다. */
    private Map<String, Session> findSessions() {
        Map<String, Session> all = new LinkedHashMap<>();
        own.stream().filter(row -> evidence(row) || row.kind() == SetRow.Kind.WARMUP).forEach(row ->
            all.computeIfAbsent(row.sessionId(), id -> new Session(row.date(), new ArrayList<>())).sets().add(row));
        Map<String, Session> latest = new LinkedHashMap<>();
        all.forEach((id, session) -> {
            if (latest.size() < SESSIONS && session.sets().stream().anyMatch(this::evidence)) {
                latest.put(id, session);
            }
        });
        return latest;
    }

    /** 능력을 재는 데 쓰는 본 세트. 단위가 다른 세트는 섞지 않는다. */
    private boolean evidence(SetRow row) {
        if (exercise.timed()) {
            return row.kind() != SetRow.Kind.WARMUP;
        }
        return row.effort() && "KG".equals(unit) == (row.kg() != null);
    }

    String unit() {
        return unit;
    }

    Set<String> sessionIds() {
        return sessions.keySet();
    }

    /** WeightEngine.Session 과 SetLog 의 필드 이름 그대로다. */
    List<Map<String, Object>> history(Set<String> painfulSessions) {
        List<Map<String, Object>> history = new ArrayList<>();
        sessions.forEach((id, session) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("exerciseId", exercise.id());
            entry.put("equipmentId", null);
            entry.put("unit", unit);
            entry.put("daysAgo", (int) ChronoUnit.DAYS.between(session.date(), today));
            entry.put("sets", session.sets().stream().map(set -> log(set, painfulSessions.contains(id))).toList());
            history.add(entry);
        });
        return history;
    }

    private Map<String, Object> log(SetRow set, boolean pain) {
        Map<String, Object> log = new LinkedHashMap<>();
        log.put("kg", exercise.timed() ? null : set.kg());
        log.put("reps", exercise.timed() ? null : set.reps());
        log.put("rir", set.rir());
        log.put("rpe", set.rpe());
        log.put("failure", set.failure());
        log.put("pain", pain);
        log.put("poorForm", false);
        log.put("warmup", set.kind() == SetRow.Kind.WARMUP);
        return log;
    }

    List<Map<String, Object>> recent() {
        return sessions.values().stream().map(this::top).map(set -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("date", set.date().toString());
            entry.put("weightKg", exercise.timed() ? null : set.kg());
            entry.put("reps", exercise.timed() ? null : set.reps());
            entry.put("rir", set.rir());
            return entry;
        }).toList();
    }

    Map<String, Object> trend() {
        List<SetRow> tops = tops(TREND_SESSIONS);
        if (tops.size() < TREND_SESSIONS) {
            return null;
        }
        double change = change(strength(tops.getLast()), strength(tops.getFirst()));
        Map<String, Object> trend = new LinkedHashMap<>();
        trend.put("direction", Math.abs(change) < FLAT_PCT ? "FLAT" : change > 0 ? "UP" : "DOWN");
        trend.put("changePct", round(change, 1));
        return trend;
    }

    /** 평균은 실제로 들지 않은 무게가 되므로, 가운데 세션의 세트를 그대로 쓴다. */
    Map<String, Object> representative() {
        List<SetRow> tops = tops(REPRESENTATIVE_SESSIONS).stream()
            .sorted(Comparator.comparingDouble(this::strength)).toList();
        return tops.isEmpty() ? null : record(tops.get((tops.size() - 1) / 2));
    }

    Map<String, Object> best() {
        Map<String, Object> best = new LinkedHashMap<>();
        best.put("days90", best(row -> within(row, DAYS_QUARTER)));
        best.put("days365", best(row -> within(row, DAYS_YEAR)));
        best.put("allTime", best(row -> true));
        return best;
    }

    private Map<String, Object> best(Predicate<SetRow> period) {
        return measurable() ? own.stream().filter(this::evidence).filter(period).max(order()).map(this::record)
            .orElse(null) : null;
    }

    /** 90일 최고 추정 1RM. 상대 근력의 분자다. */
    OptionalDouble strongest() {
        return maximum(own.stream().filter(row -> evidence(row) && within(row, DAYS_QUARTER)));
    }

    /** 운동마다 자기 기록끼리 비교한 비율의 중앙값. 다른 운동의 kg 을 서로 비교하지 않는다. */
    Map<String, Object> muscle() {
        Map<String, List<SetRow>> byExercise = rows.stream().filter(SetRow::effort)
            .collect(Collectors.groupingBy(SetRow::exerciseId));
        Map<String, Object> muscle = new LinkedHashMap<>();
        muscle.put("growth90dPct", growth(byExercise.values(), DAYS_QUARTER));
        muscle.put("growth365dPct", growth(byExercise.values(), DAYS_YEAR));
        muscle.put("nowVsAllTimePct", median(byExercise.values().stream().map(sets -> {
            OptionalDouble now = maximum(sets.stream().filter(row -> within(row, DAYS_QUARTER)));
            return now.isEmpty() ? null : now.getAsDouble() / maximum(sets.stream()).orElseThrow() * 100;
        })));
        return muscle;
    }

    /** 기간의 앞 절반과 뒤 절반에서 최고 추정 1RM 을 비교한다. 한쪽에 기록이 없는 운동은 뺀다. */
    private Double growth(Collection<List<SetRow>> exercises, int days) {
        return median(exercises.stream().map(sets -> {
            OptionalDouble before = maximum(sets.stream().filter(row -> within(row, days) && !within(row, days / 2)));
            OptionalDouble after = maximum(sets.stream().filter(row -> within(row, days / 2)));
            return before.isEmpty() || after.isEmpty() ? null : change(before.getAsDouble(), after.getAsDouble());
        }));
    }

    Map<String, Object> volume() {
        Map<String, Object> volume = new LinkedHashMap<>();
        volume.put("exercise", volume(own));
        volume.put("muscle", volume(rows));
        return volume;
    }

    private Map<String, Object> volume(List<SetRow> source) {
        Map<String, Object> volume = new LinkedHashMap<>();
        for (int days : List.of(DAYS_WEEK, DAYS_MONTH)) {
            List<SetRow> done = source.stream().filter(row -> row.kind().work() && within(row, days)).toList();
            volume.put("days" + days, Map.of("sets", done.size(), "kg", round(done.stream()
                .filter(row -> row.kg() != null && !timed.contains(row.exerciseId()))
                .mapToDouble(row -> row.kg() * row.reps()).sum(), 1)));
        }
        return volume;
    }

    Map<String, Object> failures() {
        Map<String, Object> failures = new LinkedHashMap<>();
        failures.put("lastSession", (int) efforts(1).filter(SetRow::failure).count());
        failures.put("days28", (int) own.stream()
            .filter(row -> evidence(row) && row.failure() && within(row, DAYS_MONTH)).count());
        return failures;
    }

    Integer restSecMedian() {
        Double median = median(efforts(REPRESENTATIVE_SESSIONS).map(SetRow::restSec).filter(Objects::nonNull)
            .map(Integer::doubleValue));
        return median == null ? null : (int) Math.round(median);
    }

    Map<String, Object> excludedSets() {
        Map<String, Object> excluded = new LinkedHashMap<>();
        for (String name : List.of("drop", "assisted", "forced", "other", "invalid")) {
            excluded.put(name, 0);
        }
        own.stream().filter(row -> within(row, DAYS_MONTH) && row.kind() != SetRow.Kind.WARMUP && !evidence(row))
            .forEach(row -> excluded.merge(switch (row.kind()) {
                case DROP -> "drop";
                case ASSISTED -> "assisted";
                case FORCED -> "forced";
                case INVALID -> "invalid";
                default -> "other";
            }, 1, (count, one) -> (int) count + 1));
        return excluded;
    }

    boolean sameMuscleMaintained() {
        return rows.stream().anyMatch(row -> row.effort() && within(row, DAYS_MONTH));
    }

    /** 오늘을 포함해 days 일. */
    private boolean within(SetRow row, int days) {
        return row.date().isAfter(today.minusDays(days));
    }

    private boolean measurable() {
        return "BODYWEIGHT".equals(unit) || "KG".equals(unit) && comparable.contains(exercise.id());
    }

    /** 무게를 드는 운동은 추정 1RM, 맨몸 운동은 횟수. */
    private double strength(SetRow row) {
        return row.kg() == null || !comparable.contains(row.exerciseId()) ? row.reps() : row.estimatedMax();
    }

    private Comparator<SetRow> order() {
        return measurable()
            ? Comparator.comparingDouble(this::strength).thenComparingDouble(row -> row.kg() == null ? 0 : row.kg())
            : Comparator.<SetRow>comparingDouble(row -> row.kg() == null ? 0 : row.kg()).thenComparingInt(SetRow::reps);
    }

    private SetRow top(Session session) {
        return session.sets().stream().filter(this::evidence).max(order()).orElseThrow();
    }

    /** 최근 세션부터 세션마다 가장 잘한 세트 하나. */
    private List<SetRow> tops(int count) {
        return measurable() ? sessions.values().stream().limit(count).map(this::top).toList() : List.of();
    }

    private Stream<SetRow> efforts(int count) {
        return sessions.values().stream().limit(count).flatMap(session -> session.sets().stream())
            .filter(this::evidence);
    }

    private OptionalDouble maximum(Stream<SetRow> sets) {
        return sets.filter(row -> row.kg() != null && comparable.contains(row.exerciseId()))
            .mapToDouble(SetRow::estimatedMax).max();
    }

    private Map<String, Object> record(SetRow set) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("estimatedMaxKg", set.kg() == null ? null : round(set.estimatedMax(), 1));
        record.put("weightKg", set.kg());
        record.put("reps", set.reps());
        record.put("date", set.date().toString());
        return record;
    }

    static double change(double before, double after) {
        return (after / before - 1) * 100;
    }

    static Double round(double value, int scale) {
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }

    private static Double median(Stream<Double> values) {
        List<Double> sorted = values.filter(Objects::nonNull).sorted().toList();
        if (sorted.isEmpty()) {
            return null;
        }
        int middle = sorted.size() / 2;
        return round(sorted.size() % 2 == 1 ? sorted.get(middle)
            : (sorted.get(middle - 1) + sorted.get(middle)) / 2, 1);
    }
}
