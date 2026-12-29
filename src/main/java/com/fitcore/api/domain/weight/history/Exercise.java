package com.fitcore.api.domain.weight.history;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import com.fitcore.api.domain.routine.util.MuscleMapper;

/** 카탈로그의 운동 하나. 카탈로그에 없는 운동은 id 말고는 모두 null 이다. */
record Exercise(String id, String nameKr, String nameEn, String primaryMuscle, String secondaryMuscle,
                String equipment, String movementType, String painTriggers) {

    static Exercise unknown(String id) {
        return new Exercise(id, null, null, null, null, null, null, null);
    }

    String movement() {
        String type = key(movementType).toUpperCase(Locale.ROOT);
        return Set.of("COMPOUND", "ISOLATION").contains(type) ? type : null;
    }

    /** 변형 동작은 무게가 크게 달라 대표 종목으로 묶지 않는다. */
    String kind() {
        return switch (key(nameEn)) {
            case "back squat", "front squat" -> "SQUAT";
            case "deadlift", "conventional deadlift" -> "DEADLIFT";
            case "barbell bench press" -> "BENCH";
            case "barbell overhead press" -> "OHP";
            default -> "OTHER";
        };
    }

    /** 버티는 운동과 유산소는 reps 에 적힌 수가 횟수인지 초인지 알 수 없다. */
    boolean timed() {
        return Set.of("static", "cardio").contains(key(movementType));
    }

    /** 적힌 kg 은 몸무게에 더한 무게일 수 있다. 그러면 추정 1RM 이나 증가율을 계산할 수 없다. */
    boolean usesBodyweight() {
        return tokens(equipment).contains("bodyweight");
    }

    /** 박스, 밴드, 공은 kg 으로 고르는 기구가 아니다. */
    boolean takesWeight() {
        return tokens(equipment).stream()
            .anyMatch(Set.of("barbell", "dumbbell", "cable", "machine", "plate")::contains);
    }

    boolean named(String name) {
        String wanted = key(name);
        return !wanted.isEmpty() && (wanted.equals(key(nameKr)) || wanted.equals(key(nameEn)));
    }

    /** 루틴의 통증 제외와 같은 기준이다. */
    boolean loads(Set<String> painAreas) {
        if (painAreas.isEmpty()) {
            return false;
        }
        Set<String> affected = MuscleMapper.painTriggers(painAreas);
        return Stream.of(primaryMuscle, secondaryMuscle, painTriggers).map(Exercise::tokens).flatMap(List::stream)
            .anyMatch(affected::contains);
    }

    private static List<String> tokens(String csv) {
        return Arrays.stream(key(csv).split(",")).map(String::strip).filter(token -> !token.isEmpty()).toList();
    }

    private static String key(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }
}
