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
    /** 활성 계정이지만 크레딧을 낼 트레이너가 없거나 하나로 정해지지 않는다. */
    static final String TRAINER_REQUIRED = "AI_TRAINER_REQUIRED";
    static final String CREDIT_EXHAUSTED = "AI_CREDIT_EXHAUSTED";
    static final String DUPLICATE_REQUEST = "AI_DUPLICATE_REQUEST";
    static final String REQUEST_KEY_INVALID = "AI_IDEMPOTENCY_KEY_INVALID";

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

    static PaidAiException trainerRequired() {
        return new PaidAiException(HttpStatus.FORBIDDEN, TRAINER_REQUIRED,
            "담당 트레이너 한 명과 연결되어 있어야 AI 기능을 쓸 수 있습니다. 직접 기록은 계속 이용할 수 있습니다.", 0);
    }

    /** 저절로 채워지지 않으므로 Retry-After 가 없다. 얼마가 남았는지, 누가 썼는지는 알리지 않는다. */
    static PaidAiException creditExhausted() {
        return new PaidAiException(HttpStatus.TOO_MANY_REQUESTS, CREDIT_EXHAUSTED,
            "트레이너의 AI 크레딧이 부족합니다. 직접 기록은 계속 이용할 수 있습니다.", 0);
    }

    static PaidAiException duplicateRequest() {
        return new PaidAiException(HttpStatus.CONFLICT, DUPLICATE_REQUEST,
            "이미 처리한 요청입니다. 결과를 확인하고, 필요하면 새로 요청해 주세요.", 0);
    }

    static PaidAiException invalidRequestKey() {
        return new PaidAiException(HttpStatus.BAD_REQUEST, REQUEST_KEY_INVALID, "요청 키 형식이 올바르지 않습니다.", 0);
    }
}
