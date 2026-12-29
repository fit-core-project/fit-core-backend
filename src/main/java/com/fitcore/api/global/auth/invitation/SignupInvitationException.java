package com.fitcore.api.global.auth.invitation;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 초대를 확인하지 못한 가입의 거절. 초대 코드나 초대 모듈의 오류 내용은 담지 않는다. */
@Getter
public class SignupInvitationException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private SignupInvitationException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static SignupInvitationException required() {
        return new SignupInvitationException(HttpStatus.FORBIDDEN, "INVITATION_REQUIRED",
            "초대 코드가 있어야 가입할 수 있습니다.");
    }

    static SignupInvitationException invalid() {
        return new SignupInvitationException(HttpStatus.FORBIDDEN, "INVITATION_INVALID",
            "사용할 수 없는 초대 코드입니다.");
    }

    static SignupInvitationException unavailable() {
        return new SignupInvitationException(HttpStatus.SERVICE_UNAVAILABLE, "INVITATION_UNAVAILABLE",
            "지금은 가입할 수 없습니다. 잠시 뒤 다시 시도해 주세요.");
    }
}
