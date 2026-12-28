package com.fitcore.api.domain.trainer.account;

/** 관리 사유. 개인정보·건강정보가 이력에 남지 않도록 자유 입력은 받지 않는다. */
public enum AdminReasonCode {
    INCOMPLETE_APPLICATION,
    IDENTITY_UNCONFIRMED,
    POLICY_VIOLATION,
    SECURITY_RISK,
    OWNER_REQUEST,
    OTHER
}
