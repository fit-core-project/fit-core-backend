package com.fitcore.api.domain.trainer.cost;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 주기 하나에서 지금까지 묶인 금액. 예약 판단과 관리자 화면이 같은 계산을 쓴다.
 *
 * <p>사용률은 예비 + 개발·평가 전액 + 외부 사용분 + 정산액 + 예약액을 지급액으로 나눈 값이다. 예비를 빼면 나머지를 다 써도
 * 90% 라서 95% 차단이 작동하지 않는다.
 */
record BudgetPosition(BudgetCycle cycle, Map<BudgetPool, PoolUse> uses) {
    private static final int WARN_PERCENT = 70;
    private static final int LIMIT_PERCENT = 85;
    private static final int STOP_PERCENT = 95;

    enum State {
        OFF, OK, WARN, LIMIT, STOP
    }

    record PoolUse(long committed, long held) {
        static final PoolUse NONE = new PoolUse(0, 0);
    }

    PoolUse use(BudgetPool pool) {
        return uses.getOrDefault(pool, PoolUse.NONE);
    }

    long committed() {
        return uses.values().stream().mapToLong(PoolUse::committed).sum();
    }

    long held() {
        return uses.values().stream().mapToLong(PoolUse::held).sum();
    }

    long used() {
        return cycle.reserve() + cycle.qaHeld() + cycle.external() + committed() + held();
    }

    /** 표시용. 내림이라 70.00 으로 보이면 실제로도 70% 이상이다. */
    BigDecimal usedPercent() {
        return BigDecimal.valueOf(used()).multiply(BigDecimal.valueOf(100))
            .divide(BigDecimal.valueOf(cycle.grant()), 2, RoundingMode.DOWN);
    }

    /** 풀 상한을 먼저 본다. */
    Optional<BudgetBlock> check(BudgetPool pool, FeaturePlan plan) {
        return plan.maxCost() > poolRoom(pool) ? Optional.of(BudgetBlock.POOL_LIMIT) : checkTotal(plan);
    }

    /** 이 풀에서 실제로 더 예약할 수 있는 금액. */
    long available(BudgetPool pool) {
        return Math.min(poolRoom(pool), available());
    }

    long available() {
        return Math.min(roomBelow(STOP_PERCENT), pools().mapToLong(this::poolRoom).sum());
    }

    /** 비율만이 아니라 실제로 예약이 되는지까지 본다. 95% 에 닿기 전에 막으므로 비율만 보면 STOP 이 나오지 않는다. */
    State state(List<FeaturePlan> plans) {
        if (pools().noneMatch(pool -> plans.stream().anyMatch(plan -> check(pool, plan).isEmpty()))) {
            return State.STOP;
        }
        if (reached(LIMIT_PERCENT) || plans.stream().anyMatch(plan -> checkTotal(plan).isPresent())) {
            return State.LIMIT;
        }
        return reached(WARN_PERCENT) ? State.WARN : State.OK;
    }

    /** 풀에 여유가 있어도 합계 때문에 모든 기능이 막혔는지. */
    boolean totalExhausted(List<FeaturePlan> plans) {
        return plans.stream().allMatch(plan -> checkTotal(plan).isPresent());
    }

    /** 어느 한 풀이라도 가장 싼 기능조차 예약하지 못하는지. */
    boolean poolExhausted(List<FeaturePlan> plans) {
        return pools().anyMatch(pool -> plans.stream().allMatch(plan -> plan.maxCost() > poolRoom(pool)));
    }

    private static Stream<BudgetPool> pools() {
        return Stream.of(BudgetPool.values());
    }

    private Optional<BudgetBlock> checkTotal(FeaturePlan plan) {
        if (plan.maxCost() > roomBelow(STOP_PERCENT)) {
            return Optional.of(BudgetBlock.CYCLE_STOP);
        }
        return plan.feature().highCost() && plan.maxCost() > roomBelow(LIMIT_PERCENT)
            ? Optional.of(BudgetBlock.HIGH_COST_LIMIT) : Optional.empty();
    }

    private long poolRoom(BudgetPool pool) {
        PoolUse use = use(pool);
        return Math.max(0, cycle.limit(pool) - use.committed() - use.held());
    }

    /** 합계가 percent 에 닿지 않는 가장 큰 추가 금액. 정확히 percent 가 되는 금액은 포함하지 않는다. */
    private long roomBelow(int percent) {
        return Math.max(0, (cycle.grant() * percent - 1) / 100 - used());
    }

    private boolean reached(int percent) {
        return used() * 100 >= cycle.grant() * percent;
    }
}
