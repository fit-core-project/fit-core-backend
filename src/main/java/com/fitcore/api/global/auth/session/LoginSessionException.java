package com.fitcore.api.global.auth.session;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 로그인 세션 요청의 거절. 프론트는 SESSION_INVALID 만 로그아웃으로 본다. */
@Getter
public class LoginSessionException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private LoginSessionException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static LoginSessionException originNotAllowed() {
        return new LoginSessionException(HttpStatus.FORBIDDEN, "ORIGIN_NOT_ALLOWED", "허용하지 않은 요청입니다.");
    }

    static LoginSessionException proofInvalid() {
        return new LoginSessionException(HttpStatus.UNAUTHORIZED, "LOGIN_PROOF_INVALID",
            "로그인 확인 시간이 지났습니다. 다시 로그인해 주세요.");
    }

    static LoginSessionException proofUsed() {
        return new LoginSessionException(HttpStatus.CONFLICT, "LOGIN_PROOF_USED", "이미 처리한 로그인입니다.");
    }

    static LoginSessionException sessionInvalid() {
        return new LoginSessionException(HttpStatus.UNAUTHORIZED, "SESSION_INVALID",
            "로그인이 만료되었습니다. 다시 로그인해 주세요.");
    }

    static LoginSessionException busy() {
        return new LoginSessionException(HttpStatus.CONFLICT, "SESSION_BUSY",
            "다른 요청과 겹쳐 처리하지 못했습니다. 다시 시도해 주세요.");
    }
}
