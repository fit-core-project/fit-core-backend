package com.fitcore.api.domain.trainer.cost;

import org.springframework.core.env.Environment;

/** 이 서버가 실제 선불 방식인지. 읽는 법은 원장과 같은 AiBudgetConfig 하나뿐이다. */
public enum PrepaidMode {
    /** 비용 보호가 꺼져 있거나 선불 방식이 아니다. */
    OFF,
    /** 선불을 골랐지만 확인이나 금액이 빠져 예약이 모두 막힌다. */
    CLOSED,
    OPEN;

    public static PrepaidMode read(Environment environment) {
        AiBudgetConfig config = AiBudgetConfig.read(environment::getProperty);
        if (!config.enabled() || !config.prepaid()) {
            return OFF;
        }
        return config.problem() == null ? OPEN : CLOSED;
    }
}
