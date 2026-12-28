package com.fitcore.api.domain.trainer.cost;

/** 예약이나 정산을 거절한 이유. 이름이 그대로 관리자 응답의 blockReason 이 된다. */
public enum BudgetBlock {
    /** fit.trainer.cost.enabled 가 true 가 아님 */
    DISABLED,
    /** 지급·사용분·단가·유료 전환 차단 확인 중 빠진 것이 있음 */
    UNVERIFIED,
    /** 주기나 단가 설정이 없거나 잘못됐거나 승인된 상한을 넘음 */
    CONFIG_INVALID,
    CYCLE_NOT_STARTED,
    CYCLE_EXPIRED,
    /** 이미 등록된 주기와 조건이 다르거나 기간이 겹침 */
    CYCLE_CONFLICT,
    POOL_LIMIT,
    /** 이번 예약을 더하면 95% 에 닿음 */
    CYCLE_STOP,
    /** 이번 예약을 더하면 85% 에 닿는 고비용 기능 */
    HIGH_COST_LIMIT,
    FEATURE_UNAVAILABLE,
    INVALID_REQUEST,
    DUPLICATE_REQUEST,
    RESERVATION_NOT_FOUND,
    LEDGER_UNAVAILABLE
}
