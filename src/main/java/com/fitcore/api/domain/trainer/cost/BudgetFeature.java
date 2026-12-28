package com.fitcore.api.domain.trainer.cost;

/**
 * 외부 모델을 부르는 기능과 계약의 토큰 상한. 설정으로는 낮출 수만 있다.
 * IMAGE 는 지원하지 않고 STT 는 로컬이라 여기에 없으며, 요청하면 FEATURE_UNAVAILABLE 이 된다.
 */
enum BudgetFeature {
    ROUTINE(98_304, 4_096, true),
    DIET(49_152, 2_048, false),
    WORKOUT(32_768, 1_536, false),
    SUPPLEMENT(98_304, 1_536, true);

    private final int inputCap;
    private final int outputCap;
    private final boolean highCost;

    BudgetFeature(int inputCap, int outputCap, boolean highCost) {
        this.inputCap = inputCap;
        this.outputCap = outputCap;
        this.highCost = highCost;
    }

    int inputCap() {
        return inputCap;
    }

    int outputCap() {
        return outputCap;
    }

    /** 85% 부터 막는 기능 */
    boolean highCost() {
        return highCost;
    }
}
