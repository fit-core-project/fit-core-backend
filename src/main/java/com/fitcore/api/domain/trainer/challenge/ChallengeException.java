package com.fitcore.api.domain.trainer.challenge;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** ChallengeController 가 직접 응답으로 바꾼다. 메시지에 사용자 식별자나 입력값을 넣지 않는다. */
@Getter
public class ChallengeException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final long retryAfterSeconds;

    private ChallengeException(HttpStatus status, String code, String message, long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    static ChallengeException badRequest(String code, String message) {
        return new ChallengeException(HttpStatus.BAD_REQUEST, code, message, 0);
    }

    static ChallengeException forbidden(String code, String message) {
        return new ChallengeException(HttpStatus.FORBIDDEN, code, message, 0);
    }

    /** 없는 연결, 끊긴 연결, 남의 연결을 구분하지 않는다. */
    static ChallengeException notFound() {
        return new ChallengeException(HttpStatus.NOT_FOUND, "CHALLENGE_NOT_FOUND", "챌린지를 찾을 수 없습니다.", 0);
    }

    static ChallengeException conflict(String code, String message) {
        return new ChallengeException(HttpStatus.CONFLICT, code, message, 0);
    }

    static ChallengeException tooManyRequests(long retryAfterSeconds) {
        return new ChallengeException(HttpStatus.TOO_MANY_REQUESTS, "CHALLENGE_RATE_LIMIT",
            "잠시 후 다시 시도해 주세요.", retryAfterSeconds);
    }

    static ChallengeException unavailable() {
        return new ChallengeException(HttpStatus.SERVICE_UNAVAILABLE, "CHALLENGE_UNAVAILABLE",
            "챌린지를 아직 사용할 수 없습니다.", 0);
    }
}
