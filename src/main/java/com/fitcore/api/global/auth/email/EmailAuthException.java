package com.fitcore.api.global.auth.email;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 이메일 로그인과 초대 가입의 거절. 계정이 있는지는 메일함을 확인한 사람에게만 알린다. 코드는 CONTRACT29.md 에 있다. */
@Getter
class EmailAuthException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    /** 다시 시도할 수 있을 때까지의 초. 해당하지 않으면 0 */
    private final long retryAfter;

    private EmailAuthException(HttpStatus status, String code, String message, long retryAfter) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
    }

    private EmailAuthException(HttpStatus status, String code, String message) {
        this(status, code, message, 0);
    }

    static EmailAuthException emailInvalid() {
        return new EmailAuthException(HttpStatus.BAD_REQUEST, "EMAIL_INVALID", "이메일 주소를 확인해 주세요.");
    }

    static EmailAuthException passwordInvalid() {
        return new EmailAuthException(HttpStatus.BAD_REQUEST, "PASSWORD_INVALID",
            "비밀번호는 10자 이상, 72바이트 이하여야 하고 이메일 주소나 한 글자의 반복은 쓸 수 없습니다.");
    }

    static EmailAuthException codeInvalid() {
        return new EmailAuthException(HttpStatus.BAD_REQUEST, "CODE_INVALID",
            "확인 코드가 맞지 않거나 만료되었습니다. 다시 확인하거나 새 코드를 받아 주세요.");
    }

    static EmailAuthException loginFailed() {
        return new EmailAuthException(HttpStatus.UNAUTHORIZED, "EMAIL_LOGIN_FAILED",
            "이메일 또는 비밀번호가 맞지 않습니다.");
    }

    static EmailAuthException ticketInvalid() {
        return new EmailAuthException(HttpStatus.FORBIDDEN, "TICKET_INVALID",
            "가입 시간이 지났습니다. 처음부터 다시 시도해 주세요.");
    }

    static EmailAuthException alreadyRegistered() {
        return new EmailAuthException(HttpStatus.CONFLICT, "EMAIL_ALREADY_REGISTERED",
            "이미 가입된 이메일입니다. 전에 쓰던 방법으로 로그인해 주세요.");
    }

    static EmailAuthException busy() {
        return new EmailAuthException(HttpStatus.CONFLICT, "AUTH_BUSY",
            "다른 요청과 겹쳐 처리하지 못했습니다. 다시 시도해 주세요.");
    }

    static EmailAuthException rateLimited(long retryAfter) {
        return new EmailAuthException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
            "요청이 너무 많습니다. 잠시 뒤 다시 시도해 주세요.", retryAfter);
    }

    static EmailAuthException mailUnavailable() {
        return new EmailAuthException(HttpStatus.SERVICE_UNAVAILABLE, "EMAIL_UNAVAILABLE",
            "지금은 메일을 보낼 수 없습니다. 잠시 뒤 다시 시도해 주세요.");
    }
}
