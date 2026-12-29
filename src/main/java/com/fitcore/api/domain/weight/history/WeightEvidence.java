package com.fitcore.api.domain.weight.history;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * WeightHistoryService 의 세션에서 지금 쓰는 장비의 추천에 쓸 수 있는 것만 고른다. 없는 값을 채우거나 무게를 바꾸지 않고, 근거가
 * 되지 못하는 무게를 지울 뿐이다. 통증, 실패, 자세 표시는 지우지 않는다.
 */
public final class WeightEvidence {
    /** 통증 뒤에 통증이 없었다고 적은 결과가 없으면 이 동안은 새 세션이 있어도 통증이 남은 것으로 본다. */
    private static final int OPEN_PAIN_DAYS = 7;
    /** 엔진이 쉬었다고 보지 않는 간격. 이보다 오래된 장비 기록은 그 뒤의 장비 모르는 기록보다 앞세우지 않는다. */
    private static final int CURRENT_DAYS = 7;

    private WeightEvidence() {
    }

    /**
     * <ul>
     *   <li>다른 장비로 한 세션은 통증만 남긴다. 어느 한쪽의 장비를 모르면 지금까지처럼 모르는 채로 함께 쓴다.
     *   <li>가장 최근 날이나 아직 남은 통증의 날에 문제가 있던 세트보다 무거운 무게는, 그날과 그 전 기록에서 지운다. 가볍게 해도
     *       문제가 있었으면 예전의 무거운 기록은 지금 할 수 있는 무게가 아니다.
     *   <li>이 장비의 기록이 오래됐고 그 뒤에 장비를 모르는 기록이 있으면 둘을 함께 본다. 그 기록이 이 장비였는지 아닌지 모르는데
     *       오래된 무게만 믿으면 지금보다 무거울 수 있다.
     *   <li>통증이 남아 있으면 가장 최근 날짜에 통증 표시를 하나 둔다. 엔진은 마지막 세션 뒤의 통증만 본다.
     * </ul>
     *
     * @param equipmentId 지금 쓰는 장비. 모르면 null
     */
    public static List<Map<String, Object>> forEquipment(List<Map<String, Object>> sessions, String equipmentId) {
        Set<Integer> openPain = openPain(sessions);
        List<Map<String, Object>> comparable = sessions.stream().filter(session -> same(session, equipmentId)).toList();
        int latest = comparable.stream().mapToInt(WeightEvidence::daysAgo).min().orElse(0);

        List<Map<String, Object>> evidence = new ArrayList<>();
        for (Map<String, Object> session : sessions) {
            if (same(session, equipmentId)) {
                evidence.add(within(session, limit(comparable, daysAgo(session), latest, openPain)));
            } else if (ActualFacts.sets(session).stream().anyMatch(set -> on(set, "pain"))) {
                evidence.add(painOnly(session, daysAgo(session)));
            }
        }
        int onThis = latestWork(evidence, equipmentId);
        if (equipmentId != null && onThis > CURRENT_DAYS && latestWork(evidence, null) < onThis) {
            evidence.replaceAll(WeightEvidence::withoutEquipment);
        }
        int newest = evidence.stream().mapToInt(WeightEvidence::daysAgo).min().orElse(0);
        if (openPain.stream().anyMatch(day -> day > newest)) {
            evidence.addFirst(painOnly(sessions.getFirst(), newest));
        }
        return evidence;
    }

    /** 다른 장비로 한 것을 알고 있는 세트는 뺀다. */
    public static List<Map<String, Object>> recentOn(List<Map<String, Object>> recent, String equipmentId) {
        return recent.stream().filter(set -> same(set, equipmentId)).toList();
    }

    /** 어느 한쪽이라도 장비를 모르면 다르다고 할 수 없다. 엔진의 비교 기준과 같다. */
    public static boolean same(Map<String, Object> source, String equipmentId) {
        Object used = source.get("equipmentId");
        return used == null || equipmentId == null || used.equals(equipmentId);
    }

    /** 통증이 남아 있는 날. 다른 장비에서 생긴 통증도 같은 운동의 통증이다. */
    private static Set<Integer> openPain(List<Map<String, Object>> sessions) {
        int relieved = sessions.stream().filter(session -> Boolean.FALSE.equals(session.get("painReported")))
            .mapToInt(WeightEvidence::daysAgo).min().orElse(Integer.MAX_VALUE);
        return sessions.stream().filter(session -> on(session, "painReported")).map(WeightEvidence::daysAgo)
            .filter(day -> day <= OPEN_PAIN_DAYS && day < relieved).collect(Collectors.toSet());
    }

    /** day 의 세션에서 근거가 될 수 있는 가장 무거운 무게. 정해지지 않으면 null. */
    private static Double limit(List<Map<String, Object>> comparable, int day, int latest, Set<Integer> openPain) {
        return comparable.stream().filter(problem -> daysAgo(problem) <= day)
            .flatMap(problem -> ActualFacts.sets(problem).stream()
                .filter(set -> daysAgo(problem) == latest || openPain.contains(daysAgo(problem)) && on(set, "pain"))
                .map(set -> (Double) set.get("limitKg")))
            .filter(Objects::nonNull).min(Double::compare).orElse(null);
    }

    private static Map<String, Object> within(Map<String, Object> session, Double limitKg) {
        if (limitKg == null) {
            return session;
        }
        Map<String, Object> limited = new LinkedHashMap<>(session);
        limited.put("sets", ActualFacts.sets(session).stream().map(set -> {
            if (!(set.get("kg") instanceof Double kg) || kg <= limitKg) {
                return set;
            }
            Map<String, Object> unproven = new LinkedHashMap<>(set);
            unproven.put("kg", null);
            unproven.put("reps", null);
            return unproven;
        }).toList());
        return limited;
    }

    private static int latestWork(List<Map<String, Object>> sessions, String equipmentId) {
        return sessions.stream().filter(session -> Objects.equals(session.get("equipmentId"), equipmentId))
            .filter(session -> ActualFacts.sets(session).stream()
                .anyMatch(set -> !on(set, "warmup") && set.get("reps") != null))
            .mapToInt(WeightEvidence::daysAgo).min().orElse(Integer.MAX_VALUE);
    }

    private static Map<String, Object> withoutEquipment(Map<String, Object> session) {
        Map<String, Object> unknown = new LinkedHashMap<>(session);
        unknown.put("equipmentId", null);
        return unknown;
    }

    /** 무게 없는 준비 세트라서 능력이나 세션 수로 세지 않는다. */
    private static Map<String, Object> painOnly(Map<String, Object> session, int daysAgo) {
        Map<String, Object> set = new LinkedHashMap<>();
        for (String unknown : List.of("kg", "reps", "rir", "rpe")) {
            set.put(unknown, null);
        }
        set.put("failure", false);
        set.put("pain", true);
        set.put("poorForm", false);
        set.put("warmup", true);
        Map<String, Object> marker = new LinkedHashMap<>(session);
        marker.put("daysAgo", daysAgo);
        marker.put("sets", List.of(set));
        return marker;
    }

    private static int daysAgo(Map<String, Object> session) {
        return session.get("daysAgo") instanceof Number days ? days.intValue() : 0;
    }

    private static boolean on(Map<String, Object> source, String key) {
        return Boolean.TRUE.equals(source.get(key));
    }
}
