package com.fitcore.api.domain.trainer.paid;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 유료 AI 호출 거부. AI 장애가 아니므로 기본 응답(fallback)으로 바꾸지 않고 그대로 전달한다. */
@Getter
public class PaidAiException extends RuntimeException {
    /** 쓸 수 없는 계정(데모, 탈퇴, 정지, 휴면). 트레이너 승인과 무관하지만 기존 화면과의 계약이라 이름은 바꾸지 않는다. */
    static final String ACCOUNT_NOT_ELIGIBLE = "AI_APPROVAL_REQUIRED";
    static final String RATE_LIMIT = "AI_RATE_LIMIT";
    static final String UNAVAILABLE = "AI_PAID_UNAVAILABLE";
    static final String NOT_READY = "AI_NOT_READY";

    private final HttpStatus status;
    private final String code;
    /** 0 이면 Retry-After 를 보내지 않는다. */
    private final long retryAfterSeconds;

    private PaidAiException(HttpStatus status, String code, String message, long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    static PaidAiException accountNotEligible() {
        return new PaidAiException(HttpStatus.FORBIDDEN, ACCOUNT_NOT_ELIGIBLE,
            "활동 중인 계정으로 로그인해야 AI 기능을 쓸 수 있습니다.", 0);
    }

    /** 어느 한도(기능, 계정, 전체)에 걸렸는지는 알리지 않는다. */
    static PaidAiException limitReached(long retryAfterSeconds) {
        return new PaidAiException(HttpStatus.TOO_MANY_REQUESTS, RATE_LIMIT,
            "오늘 AI 사용 한도에 도달했습니다. 직접 기록은 계속 이용할 수 있습니다.", retryAfterSeconds);
    }

    static PaidAiException unavailable() {
        return new PaidAiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
            "지금은 AI 기능을 쓸 수 없습니다. 직접 기록은 계속 이용할 수 있습니다.", 0);
    }

    /** AI 서버가 이 기능을 받을 준비가 됐는지 확인하지 못했다. 횟수도 금액도 쓰기 전이다. */
    static PaidAiException notReady() {
        return new PaidAiException(HttpStatus.SERVICE_UNAVAILABLE, NOT_READY,
            "AI 기능이 아직 준비되지 않았습니다. 사용 횟수는 줄지 않았고 직접 기록은 계속 이용할 수 있습니다.", 0);
    }
}
