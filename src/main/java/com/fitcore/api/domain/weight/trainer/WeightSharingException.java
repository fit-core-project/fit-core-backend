package com.fitcore.api.domain.weight.trainer;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 본인이 고칠 수 있는 이유만 알려 준다. 메시지에 id 나 처방 내용을 넣지 않는다. */
@Getter
class WeightSharingException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private WeightSharingException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static WeightSharingException trainerRequired() {
        return new WeightSharingException(HttpStatus.BAD_REQUEST, "WEIGHT_TRAINER_REQUIRED",
            "연결된 트레이너가 여러 명이에요. 한 명을 골라 주세요.");
    }

    static WeightSharingException workoutShareRequired() {
        return new WeightSharingException(HttpStatus.CONFLICT, "WEIGHT_WORKOUT_SHARE_REQUIRED",
            "이 트레이너에게 운동 기록을 먼저 공유해 주세요.");
    }

    static WeightSharingException limitReached() {
        return new WeightSharingException(HttpStatus.CONFLICT, "WEIGHT_PRESCRIPTION_LIMIT",
            "처방이 너무 많아요. 쓰지 않는 처방을 지운 뒤 다시 시도해 주세요.");
    }

    static WeightSharingException busy() {
        return new WeightSharingException(HttpStatus.CONFLICT, "WEIGHT_TRAINER_BUSY", "잠시 후 다시 확인해 주세요.");
    }
}
