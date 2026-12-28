package com.fitcore.api.domain.trainer.cost;

import java.util.Optional;
import java.util.stream.Stream;

/** 이 원장에서 예약할 수 있는 풀. 개발·평가와 예비 몫은 항상 전액 차감하므로 풀로 두지 않는다. */
enum BudgetPool {
    MEMBER,
    TRAINER;

    static Optional<BudgetPool> of(String name) {
        return Stream.of(values()).filter(pool -> pool.name().equals(name)).findFirst();
    }
}
