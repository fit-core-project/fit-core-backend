package com.fitcore.api.domain.trainer.sandbox;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 샌드박스 요청 거부. 401 은 샌드박스 토큰에만 쓴다. 화면이 소유자를 로그아웃시키면 안 된다. */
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

    public static SandboxException headerMixed() {
        return new SandboxException(HttpStatus.FORBIDDEN, "SANDBOX_HEADER_MIXED", "샌드박스 계정을 한 가지 방법으로만 선택해 주세요.");
    }

    /** 만료, 소유자의 로그아웃, 초기화 등 이유는 구분해 알리지 않는다. */
    static SandboxException tokenInvalid() {
        return new SandboxException(HttpStatus.UNAUTHORIZED, "SANDBOX_TOKEN_INVALID", "샌드박스에 다시 들어가 주세요.");
    }

    static SandboxException notReady() {
        return new SandboxException(HttpStatus.CONFLICT, "SANDBOX_NOT_READY", "샌드박스를 먼저 만들어 주세요.");
    }

    /** 다시 시도해도 같다. 기록을 잃을 수 있으므로 스스로 고치지 않는다. */
    static SandboxException incomplete() {
        return new SandboxException(HttpStatus.CONFLICT, "SANDBOX_INCOMPLETE",
            "샌드박스 계정 구성이 맞지 않아 아무것도 바꾸지 않았습니다.");
    }

    static SandboxException seedPayload() {
        return new SandboxException(HttpStatus.BAD_REQUEST, "SANDBOX_SEED_PAYLOAD", "본문이나 다른 값 없이 요청해 주세요.");
    }

    /** 무엇이 달랐는지는 서버 로그에만 남긴다. */
    static SandboxException seedConflict() {
        return new SandboxException(HttpStatus.CONFLICT, "SANDBOX_SEED_CONFLICT",
            "샌드박스가 처음 상태와 달라 예시 자료를 넣지 않았습니다. 바뀐 것은 없습니다.");
    }

    static SandboxException busy() {
        return new SandboxException(HttpStatus.CONFLICT, "SANDBOX_BUSY",
            "다른 요청과 겹쳐 처리하지 못했습니다. 다시 시도해 주세요.");
    }
}
