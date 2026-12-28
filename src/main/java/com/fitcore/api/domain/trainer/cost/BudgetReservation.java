package com.fitcore.api.domain.trainer.cost;

/** 저장된 예약의 상태와, 정산에 쓰는 예약 당시의 상한·단가. */
record BudgetReservation(int maxInput, int maxOutput, long inputPrice, long outputPrice, Outcome outcome) {

    enum Status {
        HELD, SETTLED, UNUSED, UNKNOWN
    }

    record Outcome(Status status, long charged, Integer inputTokens, Integer outputTokens) {
        static final Outcome UNKNOWN = new Outcome(Status.UNKNOWN, 0, null, null);
        private static final Outcome UNUSED = new Outcome(Status.UNUSED, 0, null, null);
    }

    /** 영수증을 해석한다. 조금이라도 어긋나면 UNKNOWN 이고, 그러면 예약액 전체가 계속 차감된다. */
    Outcome read(String usage, Integer inputTokens, Integer outputTokens) {
        if ("UNUSED".equals(usage) && inputTokens == null && outputTokens == null) {
            return Outcome.UNUSED;
        }
        if ("SETTLED".equals(usage) && within(inputTokens, maxInput) && within(outputTokens, maxOutput)) {
            return new Outcome(Status.SETTLED,
                BudgetMoney.cost(inputPrice, outputPrice, inputTokens, outputTokens), inputTokens, outputTokens);
        }
        return Outcome.UNKNOWN;
    }

    private static boolean within(Integer tokens, int max) {
        return tokens != null && tokens > 0 && tokens <= max;
    }
}
