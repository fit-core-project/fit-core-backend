package com.fitcore.api.domain.trainer.account;

public enum AccountAuditAction {
    MASTER_BOOTSTRAPPED,
    MASTER_REPLACED,
    APPLICATION_APPROVED,
    APPLICATION_REJECTED,
    TRAINER_REVOKED,
    ACCOUNT_SUSPENDED,
    ACCOUNT_RESTORED
}
