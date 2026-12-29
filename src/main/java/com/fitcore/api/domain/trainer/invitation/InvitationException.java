package com.fitcore.api.domain.trainer.invitation;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 초대 자체의 오류. 정원·동의·요청 한도는 MembershipException, 역할은 AccountAccessException 을 그대로 쓴다. */
@Getter
public class InvitationException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private InvitationException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    /** 없는 코드, 만료, 철회, 교체, 이미 쓴 코드, 초대한 사람의 권한이 바뀐 코드를 구분해 알리지 않는다. */
    static InvitationException invalid() {
        return new InvitationException(HttpStatus.NOT_FOUND, "INVITATION_INVALID", "사용할 수 없는 초대입니다.");
    }

    static InvitationException notFound() {
        return new InvitationException(HttpStatus.NOT_FOUND, "INVITATION_NOT_FOUND", "초대를 찾을 수 없습니다.");
    }

    static InvitationException alreadyUsed() {
        return new InvitationException(HttpStatus.CONFLICT, "INVITATION_ALREADY_USED", "이미 사용한 초대는 철회할 수 없습니다.");
    }
}
