package com.fitcore.api.domain.trainer.account;

import lombok.Getter;

import java.time.Duration;

import org.springframework.http.HttpStatus;

/** 개별 권한과 MFA 에서 프론트가 구분해 안내해야 하는 거절. */
@Getter
public class DelegationException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    /** 다시 시도할 수 있을 때까지의 초. 해당하지 않으면 null */
    private final Long retryAfterSeconds;

    private DelegationException(HttpStatus status, String code, String message, Long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    private DelegationException(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    static DelegationException inviteNotFound() {
        return new DelegationException(HttpStatus.NOT_FOUND, "INVITE_NOT_FOUND", "초대를 찾을 수 없습니다.");
    }

    static DelegationException grantNotFound() {
        return new DelegationException(HttpStatus.NOT_FOUND, "GRANT_NOT_FOUND", "권한을 찾을 수 없습니다.");
    }

    /** 모르는 초대, 이미 쓴 초대, 취소한 초대를 구분해 알리지 않는다. */
    static DelegationException inviteInvalid() {
        return new DelegationException(HttpStatus.NOT_FOUND, "INVITE_INVALID", "더 이상 쓸 수 없는 초대입니다.");
    }

    static DelegationException inviteExpired() {
        return new DelegationException(HttpStatus.GONE, "INVITE_EXPIRED", "초대 유효 시간이 지났습니다. 새 초대를 요청해 주세요.");
    }

    /** 소셜 로그인이 알려 준 이메일이 같더라도 메일함을 확인한 이메일 로그인이 없으면 이 답이다. */
    static DelegationException emailMismatch() {
        return new DelegationException(HttpStatus.FORBIDDEN, "INVITE_EMAIL_MISMATCH",
            "초대받은 이메일로 로그인하거나, 그 이메일을 지금 계정에 연결한 뒤 다시 시도해 주세요.");
    }

    static DelegationException reauthRequired() {
        return new DelegationException(HttpStatus.FORBIDDEN, "REAUTH_REQUIRED",
            "안전을 위해 다시 로그인한 뒤 시도해 주세요.");
    }

    static DelegationException delegationRequired() {
        return new DelegationException(HttpStatus.FORBIDDEN, "DELEGATION_REQUIRED", "사용 중인 권한이 없습니다.");
    }

    static DelegationException notEnrolled() {
        return new DelegationException(HttpStatus.CONFLICT, "MFA_NOT_ENROLLED", "인증 앱을 먼저 등록해 주세요.");
    }

    static DelegationException codeInvalid() {
        return new DelegationException(HttpStatus.BAD_REQUEST, "MFA_CODE_INVALID",
            "인증 코드가 맞지 않거나 이미 사용했습니다. 새 코드를 입력해 주세요.");
    }

    static DelegationException locked(Duration remaining) {
        return new DelegationException(HttpStatus.TOO_MANY_REQUESTS, "MFA_LOCKED",
            "인증 코드를 여러 번 잘못 입력했습니다. 잠시 뒤 다시 시도해 주세요.", Math.max(1, remaining.toSeconds()));
    }

    static DelegationException mfaRequired() {
        return new DelegationException(HttpStatus.FORBIDDEN, "MFA_REQUIRED", "인증 앱으로 먼저 확인해 주세요.");
    }

    static DelegationException modeNotAllowed() {
        return new DelegationException(HttpStatus.FORBIDDEN, "MODE_NOT_ALLOWED", "이 계정에서 쓸 수 없는 화면입니다.");
    }

    static DelegationException busy() {
        return new DelegationException(HttpStatus.SERVICE_UNAVAILABLE, "DELEGATION_BUSY",
            "지금 처리할 수 없습니다. 바뀐 것이 없으니 다시 시도해 주세요.");
    }
}
