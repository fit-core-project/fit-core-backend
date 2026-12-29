package com.fitcore.api.global.auth.proof;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 로그인 확인 코드를 세션으로 바꾸는 요청의 거절. */
@Getter
class LoginProofException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private LoginProofException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static LoginProofException originNotAllowed() {
        return new LoginProofException(HttpStatus.FORBIDDEN, "ORIGIN_NOT_ALLOWED", "허용하지 않은 요청입니다.");
    }

    static LoginProofException invalid() {
        return new LoginProofException(HttpStatus.UNAUTHORIZED, "LOGIN_PROOF_INVALID",
            "로그인 확인 시간이 지났습니다. 다시 로그인해 주세요.");
    }

    static LoginProofException used() {
        return new LoginProofException(HttpStatus.CONFLICT, "LOGIN_PROOF_USED", "이미 처리한 로그인입니다.");
    }
}
