package com.fitcore.api.domain.trainer.desk;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 화면이 구분해야 하는 거부 이유. 식별자나 입력값은 담지 않는다. */
class DeskException extends ResponseStatusException {
    private final Reason reason;

    enum Reason {
        INVALID(HttpStatus.BAD_REQUEST, "입력한 내용을 확인해 주세요."),
        FORBIDDEN(HttpStatus.FORBIDDEN, "이 계정으로는 할 수 없습니다."),
        /** 없는 것, 남의 것, 끝난 것을 구분하지 않는다. */
        NOT_FOUND(HttpStatus.NOT_FOUND, "찾을 수 없습니다."),
        CONFLICT(HttpStatus.CONFLICT, "그 사이 바뀌었습니다. 다시 확인해 주세요."),
        REQUEST_REUSED(HttpStatus.CONFLICT, "이미 다른 내용으로 보낸 요청입니다."),
        SERIES_CONFLICT(HttpStatus.CONFLICT, "겹치는 날짜가 있어 아무것도 예약하지 않았습니다. 다시 확인해 주세요."),
        LIMIT(HttpStatus.CONFLICT, "더 추가할 수 없습니다. 기존 항목을 먼저 정리해 주세요."),
        BUSY(HttpStatus.CONFLICT, "잠시 후 다시 시도해 주세요."),
        PT_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "지금은 PT 일정을 쓸 수 없습니다.");

        final HttpStatus status;
        final String message;

        Reason(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }

        String code() {
            return "DESK_" + name();
        }
    }

    DeskException(Reason reason) {
        super(reason.status);
        this.reason = reason;
    }

    Reason reason() {
        return reason;
    }
}
