package com.fitcore.api.domain.trainer.sandbox;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 샌드박스 요청 거부. 401 은 쓰지 않는다. 화면이 소유자를 로그아웃시키면 안 된다. */
@Getter
public class SandboxException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    private SandboxException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static SandboxException ownerOnly() {
        return new SandboxException(HttpStatus.FORBIDDEN, "SANDBOX_OWNER_ONLY", "소유자만 사용할 수 있습니다.");
    }

    public static SandboxException routeBlocked() {
        return new SandboxException(HttpStatus.FORBIDDEN, "SANDBOX_ROUTE_BLOCKED", "샌드박스에서는 할 수 없는 작업입니다.");
    }

    public static SandboxException invalidHeader() {
        return new SandboxException(HttpStatus.BAD_REQUEST, "SANDBOX_HEADER_INVALID", "샌드박스 계정을 다시 선택해 주세요.");
    }

    static SandboxException notReady() {
        return new SandboxException(HttpStatus.CONFLICT, "SANDBOX_NOT_READY", "샌드박스를 먼저 만들어 주세요.");
    }

    static SandboxException busy() {
        return new SandboxException(HttpStatus.CONFLICT, "SANDBOX_BUSY",
            "다른 요청과 겹쳐 처리하지 못했습니다. 다시 시도해 주세요.");
    }
}
