package com.fitcore.api.domain.trainer.cost;

/** 기능에 허용한 모델 하나와 토큰 상한, 확인된 백만 토큰당 단가. */
record FeaturePlan(BudgetFeature feature, String model, int maxInput, int maxOutput, long inputPrice, long outputPrice) {

    long maxCost() {
        return BudgetMoney.cost(inputPrice, outputPrice, maxInput, maxOutput);
    }
}
