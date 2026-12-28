package com.fitcore.api.domain.trainer.cost;

/** 모델 호출 한 번의 최대 비용 예약. 호출은 이 모델과 토큰 상한을 그대로 지켜야 한다. */
public record BudgetHold(String reservationId, String model, int maxInput, int maxOutput) {
}
