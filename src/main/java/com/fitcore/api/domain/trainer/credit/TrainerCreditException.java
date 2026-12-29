package com.fitcore.api.domain.trainer.credit;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 지급·회수 요청을 거절한 이유. 던지면 그 요청은 아무것도 바꾸지 않는다. */
@Getter
class TrainerCreditException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private TrainerCreditException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static TrainerCreditException invalidInput(String message) {
        return new TrainerCreditException(HttpStatus.BAD_REQUEST, "CREDIT_INPUT_INVALID", message);
    }

    static TrainerCreditException trainerNotFound() {
        return new TrainerCreditException(HttpStatus.NOT_FOUND, "CREDIT_TRAINER_NOT_FOUND", "트레이너를 찾을 수 없습니다.");
    }

    static TrainerCreditException trainerInactive() {
        return new TrainerCreditException(HttpStatus.CONFLICT, "CREDIT_TRAINER_INACTIVE",
            "활동 중인 트레이너에게만 크레딧을 지급할 수 있습니다.");
    }

    static TrainerCreditException insufficient() {
        return new TrainerCreditException(HttpStatus.CONFLICT, "CREDIT_INSUFFICIENT",
            "남은 크레딧보다 많이 회수할 수 없습니다. 잔액을 다시 확인해 주세요.");
    }

    static TrainerCreditException requestConflict() {
        return new TrainerCreditException(HttpStatus.CONFLICT, "CREDIT_REQUEST_CONFLICT",
            "이미 다른 내용으로 처리된 요청입니다. 내용을 확인하고 새로 요청해 주세요.");
    }

    static TrainerCreditException busy() {
        return new TrainerCreditException(HttpStatus.CONFLICT, "CREDIT_BUSY",
            "다른 변경과 겹쳐 처리하지 못했습니다. 같은 요청을 다시 보내 주세요.");
    }
}
