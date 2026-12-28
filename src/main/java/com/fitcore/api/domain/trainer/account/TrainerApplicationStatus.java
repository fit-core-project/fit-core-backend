package com.fitcore.api.domain.trainer.account;

public enum TrainerApplicationStatus {
    NONE, // 응답 전용. 신청이 없거나 취소했다. DB 에는 저장하지 않는다.
    PENDING,
    APPROVED,
    REJECTED,
    REVOKED
}
