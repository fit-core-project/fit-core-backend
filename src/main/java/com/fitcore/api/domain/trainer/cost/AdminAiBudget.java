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
 *
 * <p>mode 는 선불 방식일 때만 "PREPAID" 로 나온다. 이때 호출은 실제로 과금되고 grantUsd 는 승인된 누적 사용 상한이므로,
 * 화면은 무료 지급이나 유료 전환 차단으로 표시하면 안 된다. 무료 지급 방식의 응답에는 mode 가 없다.
 *
 * <p>선불은 85%·95% 차단선이 없어 remainingUsd 가 승인 금액에서 남은 전부다. 두 풀이 한 금액을 함께 쓰므로 pools 의
 * limitUsd 와 remainingUsd 는 양쪽에 같은 공용 값이 나오며 더하면 안 된다. committedUsd 와 heldUsd 만 풀별 값이다.
 *
 * <p>externalTestReservationUsd 는 선불 원장에 실제로 적힌 외부 시험 몫이고 없으면 필드도 없다. externalUsd 에 이미 들어 있고
 * remainingUsd 에서 이미 빠져 있으므로 다시 빼면 안 된다.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AdminAiBudget(boolean enabled, String cycleId, String expiresAt, String grantUsd, String externalUsd,
                            String qaHeldUsd, String reserveUsd, String committedUsd, String heldUsd,
                            String remainingUsd, BigDecimal usedPercent, State state, List<Pool> pools,
                            BudgetBlock blockReason, @JsonInclude(JsonInclude.Include.NON_NULL) String mode,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String externalTestReservationUsd) {
    private static final BigDecimal PREPAID_WARN_PERCENT = BigDecimal.valueOf(70);

    public record Pool(String pool, String limitUsd, String committedUsd, String heldUsd, String remainingUsd) {
    }

    /** 확인된 주기가 없으면 설정에 적힌 금액도 보여주지 않는다. */
    static AdminAiBudget unconfirmed(AiBudgetConfig config) {
        String zero = BudgetMoney.usd(0);
        return new AdminAiBudget(config.enabled(), null, null, zero, zero, zero, zero, zero, zero, zero,
            BigDecimal.ZERO, State.OFF,
            Stream.of(BudgetPool.values()).map(pool -> new Pool(pool.name(), zero, zero, zero, zero)).toList(),
            config.problem(), mode(config), null);
    }

    static AdminAiBudget of(AiBudgetConfig config, BudgetPosition position, Optional<BudgetBlock> closed) {
        BudgetCycle cycle = position.cycle();
        boolean prepaid = config.prepaid();
        long shared = AiBudgetConfig.prepaidRoom(position);
        State state = closed.isPresent() ? State.OFF
            : prepaid ? prepaidState(config, position) : position.state(config.plans());
        List<Pool> pools = Stream.of(BudgetPool.values()).map(pool -> {
            PoolUse use = position.use(pool);
            long limit = prepaid ? cycle.grant() : cycle.limit(pool);
            long remaining = prepaid ? shared : position.available(pool);
            return new Pool(pool.name(), BudgetMoney.usd(limit), BudgetMoney.usd(use.committed()),
                BudgetMoney.usd(use.held()), BudgetMoney.usd(closed.isPresent() ? 0 : remaining));
        }).toList();
        long remaining = prepaid ? shared : position.available();
        return new AdminAiBudget(config.enabled(), cycle.id(), cycle.expiresAt().toString(),
            BudgetMoney.usd(cycle.grant()), BudgetMoney.usd(cycle.external()), BudgetMoney.usd(cycle.qaHeld()),
            BudgetMoney.usd(cycle.reserve()), BudgetMoney.usd(position.committed()), BudgetMoney.usd(position.held()),
            BudgetMoney.usd(closed.isPresent() ? 0 : remaining), position.usedPercent(), state, pools,
            closed.orElseGet(() -> limitReason(config, position, state)), mode(config),
            prepaid && cycle.external() > 0 ? BudgetMoney.usd(cycle.external()) : null);
    }

    /** 비율로 막지 않으므로 STOP 은 어떤 기능도, LIMIT 은 일부 기능이 남은 금액에 들어가지 않을 때만 나온다. */
    private static State prepaidState(AiBudgetConfig config, BudgetPosition position) {
        long room = AiBudgetConfig.prepaidRoom(position);
        if (config.plans().stream().allMatch(plan -> plan.maxCost() > room)) {
            return State.STOP;
        }
        if (config.plans().stream().anyMatch(plan -> plan.maxCost() > room)) {
            return State.LIMIT;
        }
        return position.usedPercent().compareTo(PREPAID_WARN_PERCENT) >= 0 ? State.WARN : State.OK;
    }

    private static String mode(AiBudgetConfig config) {
        return config.prepaid() ? AiBudgetConfig.PREPAID : null;
    }

    private static BudgetBlock limitReason(AiBudgetConfig config, BudgetPosition position, State state) {
        if (config.prepaid()) {
            return state == State.STOP || state == State.LIMIT ? BudgetBlock.CYCLE_STOP : null;
        }
        if (position.totalExhausted(config.plans())) {
            return BudgetBlock.CYCLE_STOP;
        }
        if (state == State.STOP || position.poolExhausted(config.plans())) {
            return BudgetBlock.POOL_LIMIT;
        }
        return state == State.LIMIT ? BudgetBlock.HIGH_COST_LIMIT : null;
    }
}
