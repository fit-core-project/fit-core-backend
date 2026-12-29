package com.fitcore.api.domain.weight.history;

import java.time.LocalDate;
import java.util.Locale;

import com.fitcore.api.domain.workout.util.OneRmCalculator;

/** 저장된 세트 하나. 종류를 가리고, 입력 범위를 벗어난 값은 여기서 거른다. kg 이 null 이면 무게를 적지 않은 세트다. */
record SetRow(String sessionId, LocalDate date, String exerciseId, Kind kind, Double kg, int reps,
              Double rir, Double rpe, boolean failure, Integer restSec) {
    /** WorkoutSetRequest 가 받는 범위. 예전 기록에는 이 밖의 값이 있을 수 있다. */
    private static final double MAX_KG = 500;
    private static final int MAX_REPS = 50;
    private static final int MAX_REST_SEC = 600;

    enum Kind {
        EFFORT, WARMUP, DROP, ASSISTED, FORCED, OTHER, INVALID;

        /** 한 일의 양에는 넣는다. 능력을 재는 데에는 EFFORT 만 쓴다. */
        boolean work() {
            return this == EFFORT || this == DROP || this == ASSISTED || this == FORCED;
        }
    }

    static SetRow of(String sessionId, LocalDate date, String exerciseId, int setIndex, String setType,
                     String trackingMode, Double weightKg, int reps, Double rir, Double rpe, boolean failure,
                     Integer restSec) {
        Double kg = weightKg == null || weightKg == 0 ? null : weightKg;
        String type = setType == null ? "" : setType.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        Kind kind = switch (type) {
            case "working", "failure" -> Kind.EFFORT;
            case "warmup" -> Kind.WARMUP;
            case "drop", "dropset" -> Kind.DROP;
            case "assisted" -> Kind.ASSISTED;
            case "forced" -> Kind.FORCED;
            default -> Kind.OTHER;
        };
        if (!"weightReps".equalsIgnoreCase(trackingMode)) {
            kind = Kind.OTHER;
        } else if (setIndex < 1 || reps < 1 || reps > MAX_REPS || kg != null && (kg < 0 || kg > MAX_KG)) {
            kind = Kind.INVALID;
        }
        return new SetRow(sessionId, date, exerciseId, kind, kg, reps, scale(rir), scale(rpe),
            failure || type.equals("failure"),
            restSec == null || restSec <= 0 || restSec > MAX_REST_SEC ? null : restSec);
    }

    boolean effort() {
        return kind == Kind.EFFORT;
    }

    double estimatedMax() {
        return OneRmCalculator.estimate(kg, reps);
    }

    private static Double scale(Double value) {
        return value == null || value < 0 || value > 10 ? null : value;
    }
}
