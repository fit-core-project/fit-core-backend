package com.fitcore.api.domain.trainer.account;

import lombok.Getter;

import org.springframework.http.HttpStatus;

@Getter
public class AccountAccessException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private AccountAccessException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static AccountAccessException denied() {
        return new AccountAccessException(HttpStatus.FORBIDDEN, "ACCOUNT_ACCESS_DENIED", "이 작업을 할 수 있는 권한이 없습니다.");
    }

    static AccountAccessException applicationsClosed() {
        return new AccountAccessException(HttpStatus.FORBIDDEN, "TRAINER_APPLICATIONS_CLOSED", "지금은 트레이너 신청을 받지 않습니다.");
    }

    static AccountAccessException badRequest(String message) {
        return new AccountAccessException(HttpStatus.BAD_REQUEST, "ACCOUNT_BAD_REQUEST", message);
    }

    static AccountAccessException accountNotFound() {
        return new AccountAccessException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "계정을 찾을 수 없습니다.");
    }

    static AccountAccessException applicationNotFound() {
        return new AccountAccessException(HttpStatus.NOT_FOUND, "APPLICATION_NOT_FOUND", "신청을 찾을 수 없습니다.");
    }

    static AccountAccessException selfAction() {
        return new AccountAccessException(HttpStatus.CONFLICT, "SELF_ACTION_FORBIDDEN", "본인 계정에는 할 수 없는 작업입니다.");
    }

    static AccountAccessException invalidState() {
        return new AccountAccessException(HttpStatus.CONFLICT, "INVALID_STATE", "현재 상태에서는 할 수 없는 작업입니다.");
    }

    static AccountAccessException applicationCooldown() {
        return new AccountAccessException(HttpStatus.CONFLICT, "APPLICATION_COOLDOWN", "거절된 신청은 24시간 뒤에 다시 낼 수 있습니다.");
    }
}
