package com.fitcore.api.domain.trainer.account;

public enum AccountAuditAction {
    MASTER_BOOTSTRAPPED,
    MASTER_REPLACED,
    APPLICATION_APPROVED, // 더 기록하지 않는다. 예전 이력을 읽을 때 필요하다.
    APPLICATION_REJECTED, // 위와 같다.
    TRAINER_GRANTED,
    TRAINER_REVOKED,
    ADMIN_GRANTED, // 관리자 위임의 근거. TrainerAccess 가 요청마다 확인한다.
    ADMIN_REVOKED,
    ACCOUNT_SUSPENDED,
    ACCOUNT_RESTORED
}
