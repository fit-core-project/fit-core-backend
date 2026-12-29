package com.fitcore.api.domain.trainer.membership;

import lombok.Getter;

import org.springframework.http.HttpStatus;

/** 공용 ErrorCode 에 없는 정원·신청 오류. 400·403·404 는 BusinessException 을 그대로 쓴다. */
@Getter
public class MembershipException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    /** 429 일 때만 양수 */
    private final long retryAfterSeconds;

    private MembershipException(HttpStatus status, String code, String message, long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    private static MembershipException conflict(String code, String message) {
        return new MembershipException(HttpStatus.CONFLICT, code, message, 0);
    }

    static MembershipException invalidCapacity() {
        return new MembershipException(HttpStatus.BAD_REQUEST, "TRAINER_CAPACITY_INVALID",
            "정원은 1명부터 10000명까지 정할 수 있습니다.", 0);
    }

    static MembershipException notActiveTrainer() {
        return conflict("TRAINER_NOT_ACTIVE", "활동 중인 트레이너에게만 정원을 정할 수 있습니다.");
    }

    static MembershipException capacityBelowActive() {
        return conflict("TRAINER_CAPACITY_BELOW_ACTIVE", "현재 활성 회원 수보다 적게 정할 수 없습니다.");
    }

    static MembershipException capacityNotSet() {
        return conflict("TRAINER_CAPACITY_NOT_SET", "정원이 정해지지 않아 회원을 승인할 수 없습니다.");
    }

    static MembershipException capacityFull() {
        return conflict("TRAINER_CAPACITY_FULL", "정원이 가득 차 회원을 승인할 수 없습니다.");
    }

    static MembershipException serviceConsentRequired() {
        return conflict("TRAINER_SERVICE_CONSENT_REQUIRED", "트레이너 기능 이용에 동의한 후 신청해 주세요.");
    }

    static MembershipException invalidState() {
        return conflict("TRAINER_MEMBERSHIP_INVALID_STATE", "현재 상태에서는 할 수 없는 작업입니다.");
    }

    /** 회원에게 다른 트레이너가 있다는 것만 알리고 누구인지는 알리지 않는다. */
    static MembershipException memberHasTrainer() {
        return conflict("TRAINER_MEMBER_HAS_TRAINER",
            "회원이 다른 트레이너와 연결되어 있습니다. 회원이 연결을 끝내거나 트레이너 변경을 승인해야 합니다.");
    }

    static MembershipException relationshipPaused() {
        return conflict("TRAINER_RELATIONSHIP_PAUSED", "일시 중지된 연결입니다. 회원이 다시 시작할 수 있습니다.");
    }

    static MembershipException relationshipEnded() {
        return conflict("TRAINER_RELATIONSHIP_ENDED", "이미 끝난 연결입니다. 다시 연결하려면 새로 신청해 주세요.");
    }

    static MembershipException noticeChanged() {
        return conflict("TRAINER_NOTICE_CHANGED", "안내 내용이 바뀌었습니다. 새 안내를 확인해 주세요.");
    }

    static MembershipException transferChanged() {
        return conflict("TRAINER_TRANSFER_CHANGED", "연결된 트레이너가 바뀌었습니다. 다시 확인해 주세요.");
    }

    static MembershipException rateLimited(long retryAfterSeconds) {
        return new MembershipException(HttpStatus.TOO_MANY_REQUESTS, "TRAINER_RATE_LIMIT",
            "잠시 후 다시 시도해 주세요.", retryAfterSeconds);
    }
}
