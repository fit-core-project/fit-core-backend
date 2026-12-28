package com.fitcore.api.domain.trainer.privacy;

/** 무엇을 고쳤는지의 유형만 나타낸다. 고친 값이나 운동 이름, 이유, 건강 정보를 담는 상수를 추가하지 않는다. */
public enum CorrectionType {
    EXERCISE_REPLACED,
    EXERCISE_ADDED,
    EXERCISE_REMOVED,
    ORDER_CHANGED,
    SET_COUNT_CHANGED,
    REPS_CHANGED,
    WEIGHT_CHANGED,
    REST_CHANGED
}
