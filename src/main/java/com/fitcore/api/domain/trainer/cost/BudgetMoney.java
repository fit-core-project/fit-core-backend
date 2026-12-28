package com.fitcore.api.domain.trainer.cost;

import java.math.BigDecimal;

/** 금액은 모두 마이크로달러(100만분의 1달러) 정수다. 부동소수점은 쓰지 않는다. */
final class BudgetMoney {
    private static final int SCALE = 6;
    private static final long TOKENS_PER_PRICE = 1_000_000L;

    private BudgetMoney() {
    }

    /** 주기 금액. 상한을 1센트 미만으로도 넘기지 못하게 소수 둘째 자리까지만 받는다. */
    static long cents(String usd) {
        return parse(usd, "\\d{1,3}(\\.\\d{1,2})?");
    }

    /** 백만 토큰당 단가. 0 은 확인되지 않은 단가로 본다. */
    static long price(String usdPerMillion) {
        long price = parse(usdPerMillion, "\\d{1,4}(\\.\\d{1,6})?");
        if (price == 0) {
            throw new IllegalArgumentException("price");
        }
        return price;
    }

    /** 마이크로달러 미만은 올린다. */
    static long cost(long inputPrice, long outputPrice, int inputTokens, int outputTokens) {
        long scaled = Math.addExact(
            Math.multiplyExact(inputPrice, (long) inputTokens), Math.multiplyExact(outputPrice, (long) outputTokens));
        return Math.ceilDiv(scaled, TOKENS_PER_PRICE);
    }

    /** 반올림 없이 소수 둘째 자리 이상으로 적는다. */
    static String usd(long micro) {
        BigDecimal value = BigDecimal.valueOf(micro, SCALE).stripTrailingZeros();
        return value.setScale(Math.max(2, value.scale())).toPlainString();
    }

    private static long parse(String text, String pattern) {
        if (!text.matches(pattern)) {
            throw new IllegalArgumentException("amount");
        }
        return new BigDecimal(text).movePointRight(SCALE).longValueExact();
    }
}
