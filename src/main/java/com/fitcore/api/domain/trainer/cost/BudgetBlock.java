package com.fitcore.api.domain.trainer.cost;

/** 예약이나 정산을 거절한 이유. 이름이 그대로 관리자 응답의 blockReason 이 된다. */
public enum BudgetBlock {
    /** fit.trainer.cost.enabled 가 true 가 아님 */
    DISABLED,
    /** 지급·사용분·단가·유료 전환 차단 확인 중 빠진 것이 있음. 선불이면 사용 승인·자동 충전 해제·사용분·단가 */
    UNVERIFIED,
    /** 모르는 mode 이거나, 주기나 단가나 선불 금액이 없거나 잘못됐거나 승인된 상한을 넘음 */
    CONFIG_INVALID,
    CYCLE_NOT_STARTED,
    CYCLE_EXPIRED,
    /** 이미 등록된 주기와 조건이 다르거나 기간이 겹침. 선불이면 설정한 외부 시험 몫을 원장에 적지 못한 때도 */
    CYCLE_CONFLICT,
    POOL_LIMIT,
    /** 이번 예약을 더하면 95% 에 닿음. 선불이면 승인 금액을 넘음 */
    CYCLE_STOP,
    /** 이번 예약을 더하면 85% 에 닿는 고비용 기능. 선불에서는 쓰지 않음 */
    HIGH_COST_LIMIT,
    /** 이 호출의 크레딧을 낼 트레이너의 잔액이 모자람. 금액에는 여유가 있음 */
    CREDIT_LIMIT,
    FEATURE_UNAVAILABLE,
    INVALID_REQUEST,
    DUPLICATE_REQUEST,
    RESERVATION_NOT_FOUND,
    LEDGER_UNAVAILABLE
}
