package com.fitcore.api.domain.trainer.account;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 소셜 로그인 연결·해제에서 프론트가 구분해 안내해야 하는 거절. 상대 계정의 정보는 담지 않는다. */
@Getter
public class OwnerLinkException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private OwnerLinkException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static OwnerLinkException reauthRequired() {
        return new OwnerLinkException(HttpStatus.FORBIDDEN, "REAUTH_REQUIRED",
            "안전을 위해 다시 로그인한 뒤 시도해 주세요.");
    }

    static OwnerLinkException unlinkForbidden() {
        return new OwnerLinkException(HttpStatus.FORBIDDEN, "UNLINK_FORBIDDEN",
            "지금 로그인한 소셜 계정과 소유자 로그인은 연결을 해제할 수 없습니다.");
    }

    static OwnerLinkException reverseRequired() {
        return new OwnerLinkException(HttpStatus.CONFLICT, "REVERSE_REQUIRED",
            "연결하려는 소셜 로그인의 계정을 유지해야 합니다. 그 소셜로 로그인한 뒤 지금 쓰는 로그인을 연결해 주세요.");
    }

    static OwnerLinkException conflict() {
        return new OwnerLinkException(HttpStatus.CONFLICT, "LINK_CONFLICT",
            "이미 다른 계정에서 사용 중이라 연결할 수 없는 소셜 로그인입니다.");
    }
}
