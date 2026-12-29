package com.fitcore.api.domain.weight.history;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 운동 기록에 추천의 실제 결과를 날짜별로 합친다. DB 와 시계를 쓰지 않는다.
 *
 * <p>같은 세트가 운동 기록과 추천 결과에 모두 남는다. 그래서 하루에 운동 기록이 있으면 무게는 그 기록만 쓰고, 실제 결과에서는
 * 장비와 실패, 자세, 통증만 더한다. 운동 기록이 없는 날만 실제 결과가 한 세션이 된다.
 *
 * <p>세션과 세트의 키는 WeightHistoryService 와 같고, 아는 것이 있을 때만 다음 키가 더 있다. {@link WeightEvidence} 가 읽는다.
 * <ul>
 *   <li>세션 painReported: 그날 이 운동의 통증을 직접 적었다. false 는 없었다고 적은 것이다
 *   <li>세트 limitKg: 문제가 있던 세트의 {@link ActualSet#limitKg}
 * </ul>
 */
final class ActualFacts {
    private static final int SESSIONS = 10;
    private static final int REST_DAYS = 5;

    private final String exerciseId;
    private final String unit;
    private final LocalDate today;
    private final List<ActualSet> actuals;

    private final List<Map<String, Object>> history = new ArrayList<>();
    private final List<Map<String, Object>> recent = new ArrayList<>();
    private final List<Map<String, Object>> doneToday = new ArrayList<>();

    /** @param workouts HistoryFacts.history 의 결과 */
    ActualFacts(String exerciseId, String unit, List<Map<String, Object>> workouts, List<ActualSet> actuals,
                LocalDate today) {
        this.exerciseId = exerciseId;
        this.unit = unit;
        this.today = today;
        this.actuals = actuals;
        workouts.forEach(session -> history.add(copy(session)));

        Map<Object, List<Map<String, Object>>> workoutDays = history.stream()
            .collect(Collectors.groupingBy(session -> session.get("daysAgo")));
        Map<LocalDate, List<ActualSet>> days = actuals.stream().collect(Collectors.groupingBy(ActualSet::date,
            () -> new TreeMap<>(Comparator.reverseOrder()), Collectors.toList()));
        Map<String, Integer> kept = new HashMap<>();
        days.forEach((date, sets) -> {
            List<Map<String, Object>> sameDay = workoutDays.get(daysAgo(date));
            if (sameDay != null) {
                attach(sameDay, date, sets);
            } else if (date.equals(today)) {
                sets.stream().filter(set -> set.load() || set.failed() || set.poorForm()).map(ActualFacts::done)
                    .forEach(doneToday::add);
            } else {
                byEquipment(sets).forEach((equipmentId, own) -> {
                    if (kept.merge(String.valueOf(equipmentId), 1, Integer::sum) <= SESSIONS) {
                        addSession(date, equipmentId, own);
                    }
                });
                reportPain(date, sets);
            }
        });
        history.sort(Comparator.comparingInt(session -> (int) session.get("daysAgo")));
    }

    /** 최근 세션이 앞. 운동 기록 10번에 더해, 운동 기록이 없는 날의 실제 결과가 장비마다 10번까지 있다. */
    List<Map<String, Object>> history() {
        return history;
    }

    /** 실제 결과로만 아는 날은 어느 장비였는지 equipmentId 로 함께 알린다. */
    List<Map<String, Object>> recent(List<Map<String, Object>> workouts) {
        List<Map<String, Object>> all = new ArrayList<>(workouts);
        all.addAll(recent);
        all.sort(Comparator.comparing((Map<String, Object> set) -> (String) set.get("date")).reversed());
        return List.copyOf(all.subList(0, Math.min(SESSIONS, all.size())));
    }

    /** 오늘 이 운동을 저장하기 전에 결과만 남긴 본 세트. 오래된 것이 앞이다. */
    List<Map<String, Object>> doneToday() {
        return doneToday;
    }

    boolean painToday() {
        return actuals.stream().anyMatch(set -> set.hurt() && set.date().equals(today));
    }

    Integer restSecMedian() {
        Set<LocalDate> latest = actuals.stream().filter(set -> set.restSec() != null).map(ActualSet::date).distinct()
            .sorted(Comparator.reverseOrder()).limit(REST_DAYS).collect(Collectors.toSet());
        List<Integer> rests = actuals.stream().filter(set -> latest.contains(set.date())).map(ActualSet::restSec)
            .filter(Objects::nonNull).sorted().toList();
        return rests.isEmpty() ? null : rests.get((rests.size() - 1) / 2);
    }

    // ---------------------------------------------------------------- 운동 기록이 있는 날

    /**
     * 무게와 횟수가 같은 세트끼리 하나씩 짝짓는다. 본 세트가 모두 같은 장비의 결과와 짝이 맞을 때만 그 세션의 장비를 안다고 본다.
     * 짝이 없거나 장비를 모르는 세션의 문제는 결과를 남긴 장비의 세션으로 따로 남긴다. 무게는 두 번 세지 않도록 넣지 않는다.
     */
    private void attach(List<Map<String, Object>> sessions, LocalDate date, List<ActualSet> sets) {
        Map<Map<String, Object>, ActualSet> pairs = new IdentityHashMap<>();
        Map<ActualSet, Map<String, Object>> owners = new IdentityHashMap<>();
        for (ActualSet actual : sets) {
            for (Map<String, Object> session : sessions) {
                Map<String, Object> pair = work(session).stream()
                    .filter(set -> !pairs.containsKey(set) && same(actual, set)).findFirst().orElse(null);
                if (pair != null) {
                    pairs.put(pair, actual);
                    owners.put(actual, session);
                    addTo(pair, actual);
                    break;
                }
            }
        }
        for (Map<String, Object> session : sessions) {
            List<ActualSet> paired = work(session).stream().map(pairs::get).toList();
            if (!paired.isEmpty() && paired.stream().allMatch(actual -> actual != null
                && actual.equipmentId() != null && actual.equipmentId().equals(paired.getFirst().equipmentId()))) {
                session.put("equipmentId", paired.getFirst().equipmentId());
            }
        }
        byEquipment(sets.stream().filter(ActualSet::flagged).filter(actual -> !owners.containsKey(actual)
            || !Objects.equals(owners.get(actual).get("equipmentId"), actual.equipmentId())).toList())
            .forEach((equipmentId, flagged) -> history.add(
                session(date, equipmentId, flagged.stream().map(this::flagsOnly).toList())));
        reportPain(date, sets);
    }

    private boolean same(ActualSet actual, Map<String, Object> set) {
        return actual.load() && set.get("kg") instanceof Double kg && Math.abs(kg - actual.kg()) < 0.01
            && actual.reps().equals(set.get("reps"));
    }

    private static void addTo(Map<String, Object> set, ActualSet actual) {
        set.merge("failure", actual.failed(), (a, b) -> (boolean) a || (boolean) b);
        set.merge("poorForm", actual.poorForm(), (a, b) -> (boolean) a || (boolean) b);
        set.merge("pain", actual.hurt(), (a, b) -> (boolean) a || (boolean) b);
        if (set.get("rir") == null) {
            set.put("rir", actual.rir());
        }
        if (actual.limitKg() != null) {
            set.put("limitKg", actual.limitKg());
        }
    }

    // ---------------------------------------------------------------- 실제 결과만 있는 날

    private void addSession(LocalDate date, String equipmentId, List<ActualSet> sets) {
        List<Map<String, Object>> logs = sets.stream().filter(set -> set.load() || set.flagged())
            .map(set -> set.effort() && kilograms() ? log(set, set.kg(), set.reps()) : flagsOnly(set)).toList();
        if (!logs.isEmpty()) {
            history.add(session(date, equipmentId, logs));
        }
        if (kilograms()) {
            sets.stream().filter(ActualSet::load)
                .max(Comparator.comparingDouble((ActualSet set) -> set.kg() * (1 + set.reps() / 30.0))
                    .thenComparingDouble(ActualSet::kg))
                .ifPresent(best -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("date", date.toString());
                    entry.put("weightKg", best.kg());
                    entry.put("reps", best.reps());
                    entry.put("rir", best.rir());
                    entry.put("equipmentId", equipmentId);
                    recent.add(entry);
                });
        }
    }

    /** 결과의 kg 이 무엇의 무게인지는 운동 기록의 단위로만 안다. 그 단위가 kg 이 아니거나 모르면 숫자를 쓰지 않는다. */
    private boolean kilograms() {
        return "KG".equals(unit);
    }

    // ---------------------------------------------------------------- 공통

    private void reportPain(LocalDate date, List<ActualSet> sets) {
        boolean hurt = sets.stream().anyMatch(ActualSet::hurt);
        if (hurt || sets.stream().anyMatch(set -> Boolean.FALSE.equals(set.pain()))) {
            history.stream().filter(session -> session.get("daysAgo").equals(daysAgo(date)))
                .forEach(session -> session.put("painReported", hurt));
        }
    }

    private int daysAgo(LocalDate date) {
        return (int) ChronoUnit.DAYS.between(date, today);
    }

    private static Map<String, List<ActualSet>> byEquipment(List<ActualSet> sets) {
        Map<String, List<ActualSet>> grouped = new LinkedHashMap<>();
        sets.forEach(set -> grouped.computeIfAbsent(set.equipmentId(), id -> new ArrayList<>()).add(set));
        return grouped;
    }

    private Map<String, Object> session(LocalDate date, String equipmentId, List<Map<String, Object>> sets) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("exerciseId", exerciseId);
        session.put("equipmentId", equipmentId);
        session.put("unit", unit);
        session.put("daysAgo", daysAgo(date));
        session.put("sets", sets);
        return session;
    }

    /** 본 세트가 아닌 세트의 통증은 준비 세트로 넘긴다. 엔진은 준비 세트에서도 통증만은 본다. */
    private Map<String, Object> flagsOnly(ActualSet set) {
        return log(set, null, null);
    }

    private Map<String, Object> log(ActualSet set, Double kg, Integer reps) {
        Map<String, Object> log = new LinkedHashMap<>();
        log.put("kg", kg);
        log.put("reps", reps);
        log.put("rir", set.rir());
        log.put("rpe", null);
        log.put("failure", set.failed());
        log.put("pain", set.hurt());
        log.put("poorForm", set.poorForm());
        log.put("warmup", !set.effort());
        if (kilograms() && set.limitKg() != null) {
            log.put("limitKg", set.limitKg());
        }
        return log;
    }

    private static Map<String, Object> done(ActualSet set) {
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("equipmentId", set.equipmentId());
        done.put("weightKg", set.kg());
        done.put("reps", set.reps());
        done.put("rir", set.rir());
        done.put("failed", set.failed());
        done.put("formIssue", set.poorForm());
        done.put("pain", set.hurt());
        done.put("restSeconds", set.restSec());
        return Collections.unmodifiableMap(done);
    }

    private static Map<String, Object> copy(Map<String, Object> session) {
        Map<String, Object> copy = new LinkedHashMap<>(session);
        copy.put("sets", sets(session).stream().<Map<String, Object>>map(LinkedHashMap::new).toList());
        return copy;
    }

    private static List<Map<String, Object>> work(Map<String, Object> session) {
        return sets(session).stream().filter(set -> !Boolean.TRUE.equals(set.get("warmup"))).toList();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> sets(Map<String, Object> session) {
        return (List<Map<String, Object>>) session.get("sets");
    }
}
