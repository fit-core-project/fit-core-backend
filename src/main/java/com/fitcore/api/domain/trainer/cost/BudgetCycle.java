package com.fitcore.api.domain.trainer.cost;

import java.time.Instant;

/** 확인된 무료 지급 한 번. external 은 이 원장 밖에서 이미 썼거나 아직 정산되지 않은 금액이다. */
record BudgetCycle(String id, Instant startsAt, Instant expiresAt, long grant, long external, long qaHeld,
                   long reserve, long memberLimit, long trainerLimit) {

    long limit(BudgetPool pool) {
        return switch (pool) {
            case MEMBER -> memberLimit;
            case TRAINER -> trainerLimit;
        };
    }

    /** external 을 뺀 모든 조건이 같은지. */
    boolean sameTerms(BudgetCycle other) {
        return withExternal(0).equals(other.withExternal(0));
    }

    BudgetCycle withExternal(long amount) {
        return new BudgetCycle(id, startsAt, expiresAt, grant, amount, qaHeld, reserve, memberLimit, trainerLimit);
    }
}
