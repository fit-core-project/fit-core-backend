package com.fitcore.api.domain.trainer.cost;

import lombok.Getter;

/** reserve 가 던지면 모델을 호출하면 안 된다. 메시지에는 이유 이름만 담는다. */
@Getter
public class AiBudgetException extends RuntimeException {
    private final BudgetBlock reason;

    AiBudgetException(BudgetBlock reason) {
        super(reason.name());
        this.reason = reason;
    }
}
