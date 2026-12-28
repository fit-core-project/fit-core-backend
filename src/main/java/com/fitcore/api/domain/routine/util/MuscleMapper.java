package com.fitcore.api.domain.routine.util;

import com.fitcore.api.domain.routine.dto.Doms;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.List;
import java.util.Map;

public final class MuscleMapper {

    private MuscleMapper() {}

    /** Mirror engines/candidate_ranker.py pain_trigger_tokens for local catalog checks only.
     * Keep the original pain input and spreadsheet slugs unchanged on the wire. */
    public static Set<String> painTriggers(Set<String> areas) {
        Set<String> triggers = new HashSet<>();
        for (String area : areas) {
            String part = area.strip().toLowerCase(Locale.ROOT).replace('_', '-').replace(' ', '-');
            triggers.add(part);
            switch (part) {
                case "shoulder", "shoulders", "어깨" -> triggers.addAll(List.of("shoulder", "shoulders", "front-deltoids", "back-deltoids"));
                case "knee", "knees", "무릎" -> triggers.addAll(List.of("knee", "knees"));
                case "wrist", "wrists", "손목" -> triggers.addAll(List.of("wrist", "wrists", "forearm"));
                case "elbow", "elbows", "팔꿈치" -> triggers.addAll(List.of("elbow", "elbows", "biceps", "triceps", "forearm"));
                case "hip", "hips", "고관절" -> triggers.addAll(List.of("hip", "hips", "gluteal", "adductor", "abductors"));
                case "lowerback", "허리" -> triggers.add("lower-back");
                case "back", "등" -> triggers.addAll(List.of("upper-back", "lower-back"));
                case "ankle", "ankles", "발목" -> triggers.addAll(List.of("ankle", "ankles", "calves"));
            }
        }
        return triggers;
    }

    public static int mapLevelToInt(String level) {
        return switch (level.toLowerCase()) {
            case "mild"     -> 1;
            case "moderate" -> 2;
            case "severe"   -> 3;
            default         -> 1;
        };
    }

    public static Map<String, Integer> convertDomsToMap(List<Doms> doms) {
        if (doms == null || doms.isEmpty()) return Collections.emptyMap();

        Map<String, Integer> result = new HashMap<>();
        for (Doms d : doms) {
            if (d.getBodyPart() == null || d.getLevel() == null) continue;
            int levelInt = mapLevelToInt(d.getLevel());
            String bodyPart = normalizeDbMuscleEnum(d.getBodyPart());
            if (!bodyPart.isBlank()) result.merge(bodyPart, levelInt, Math::max);
        }
        return result;
    }

    public static List<String> normalizeTargetMuscles(List<String> targetMuscles) {
        if (targetMuscles == null || targetMuscles.isEmpty()) return Collections.emptyList();
        return targetMuscles.stream()
            .filter(m -> m != null && !m.isBlank())
            .map(MuscleMapper::normalizeDbMuscleEnum)
            .distinct()
            .toList();
    }

    public static String normalizeDbMuscleEnum(String value) {
        return value.trim();
    }
}
