package com.fitcore.api.domain.weight.recommend;

import java.util.List;
import java.util.Map;

/** 다른 중량 패키지가 Map 으로 주는 값을 읽는다. 없거나 종류가 다르면 모르는 값(null, false, 빈 목록)이다. */
final class WeightMaps {
    private WeightMaps() {
    }

    static Double number(Map<String, Object> source, String key) {
        return source.get(key) instanceof Number value ? value.doubleValue() : null;
    }

    static Integer whole(Map<String, Object> source, String key) {
        return source.get(key) instanceof Number value ? value.intValue() : null;
    }

    static String text(Map<String, Object> source, String key) {
        Object value = source.get(key);
        return value == null ? null : value.toString();
    }

    static boolean flag(Map<String, Object> source, String key) {
        return Boolean.TRUE.equals(source.get(key));
    }

    static List<Double> numbers(Map<String, Object> source, String key) {
        return source.get(key) instanceof List<?> values
            ? values.stream().filter(Number.class::isInstance).map(value -> ((Number) value).doubleValue()).toList()
            : List.of();
    }

    static List<Map<String, Object>> maps(Map<String, Object> source, String key) {
        return source.get(key) instanceof List<?> values
            ? values.stream().filter(Map.class::isInstance).map(WeightMaps::map).toList()
            : List.of();
    }

    /** 없으면 null. 빈 Map 과 구별해야 하는 자리에서 쓴다. */
    static Map<String, Object> child(Map<String, Object> source, String key) {
        return source.get(key) instanceof Map<?, ?> value ? map(value) : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
