package com.fitcore.api.domain.trainer.cost;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fitcore.api.domain.trainer.cost.BudgetPosition.PoolUse;
import com.fitcore.api.domain.trainer.cost.BudgetPosition.State;

/**
 * GET /api/admin/ai-budget 응답. remainingUsd 는 95% 차단선과 풀 상한 안에서 더 예약할 수 있는 금액이고 막혀 있으면 0 이다.
 * 공급자 계정의 잔액이나 확정 청구액이 아니다.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AdminAiBudget(boolean enabled, String cycleId, String expiresAt, String grantUsd, String externalUsd,
                            String qaHeldUsd, String reserveUsd, String committedUsd, String heldUsd,
                            String remainingUsd, BigDecimal usedPercent, State state, List<Pool> pools,
                            BudgetBlock blockReason) {

    public record Pool(String pool, String limitUsd, String committedUsd, String heldUsd, String remainingUsd) {
    }

    /** 확인된 주기가 없으면 설정에 적힌 금액도 보여주지 않는다. */
    static AdminAiBudget unconfirmed(boolean enabled, BudgetBlock reason) {
        String zero = BudgetMoney.usd(0);
        return new AdminAiBudget(enabled, null, null, zero, zero, zero, zero, zero, zero, zero, BigDecimal.ZERO,
            State.OFF,
            Stream.of(BudgetPool.values()).map(pool -> new Pool(pool.name(), zero, zero, zero, zero)).toList(), reason);
    }

    static AdminAiBudget of(AiBudgetConfig config, BudgetPosition position, Optional<BudgetBlock> closed) {
        BudgetCycle cycle = position.cycle();
        State state = closed.isPresent() ? State.OFF : position.state(config.plans());
        List<Pool> pools = Stream.of(BudgetPool.values()).map(pool -> {
            PoolUse use = position.use(pool);
            return new Pool(pool.name(), BudgetMoney.usd(cycle.limit(pool)), BudgetMoney.usd(use.committed()),
                BudgetMoney.usd(use.held()), BudgetMoney.usd(closed.isPresent() ? 0 : position.available(pool)));
        }).toList();
        return new AdminAiBudget(config.enabled(), cycle.id(), cycle.expiresAt().toString(),
            BudgetMoney.usd(cycle.grant()), BudgetMoney.usd(cycle.external()), BudgetMoney.usd(cycle.qaHeld()),
            BudgetMoney.usd(cycle.reserve()), BudgetMoney.usd(position.committed()), BudgetMoney.usd(position.held()),
            BudgetMoney.usd(closed.isPresent() ? 0 : position.available()), position.usedPercent(), state, pools,
            closed.orElseGet(() -> limitReason(config, position, state)));
    }

    private static BudgetBlock limitReason(AiBudgetConfig config, BudgetPosition position, State state) {
        if (position.totalExhausted(config.plans())) {
            return BudgetBlock.CYCLE_STOP;
        }
        if (state == State.STOP || position.poolExhausted(config.plans())) {
            return BudgetBlock.POOL_LIMIT;
        }
        return state == State.LIMIT ? BudgetBlock.HIGH_COST_LIMIT : null;
    }
}
