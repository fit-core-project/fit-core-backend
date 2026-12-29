package com.fitcore.api.domain.trainer.cost;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.cost.BudgetReservation.Outcome;
import com.fitcore.api.domain.trainer.cost.BudgetReservation.Status;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;

/**
 * 외부 모델 호출 전에 최대 비용을 예약하고, 호출 뒤 영수증으로 정산한다.
 *
 * <p>reserve 가 정상 반환했을 때만 호출할 수 있다. 예약은 부르는 쪽의 트랜잭션과 따로 커밋되므로 호출 중에 서버가 꺼져도
 * 남는다. 정산되지 않은 예약은 시간이 지나도 풀지 않는다.
 *
 * <p>트레이너의 크레딧(V50)은 금액과 같은 트랜잭션에서 묶고 닫는다. 금액이 막히면 크레딧도 그대로이고, 크레딧이 모자라면
 * 금액도 묶지 않는다.
 */
@Slf4j
@Service
public class AiBudgetService {
    /** 만료 직전에 시작한 호출이 만료 뒤에 청구되지 않도록 미리 닫는다. */
    static final Duration EXPIRY_MARGIN = Duration.ofMinutes(10);
    private static final String UUID_TEXT = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private final AiBudgetConfig config;
    private final AiBudgetStore store;
    private final TrainerCreditLedger credits;
    private final TransactionTemplate ledger;
    private final Clock clock;

    @Autowired
    AiBudgetService(Environment environment, AiBudgetStore store, TrainerCreditLedger credits,
                    PlatformTransactionManager transactionManager) {
        this(AiBudgetConfig.read(environment::getProperty), store, credits, transactionManager, Clock.systemUTC());
    }

    AiBudgetService(AiBudgetConfig config, AiBudgetStore store, TrainerCreditLedger credits,
                    PlatformTransactionManager transactionManager, Clock clock) {
        this.config = config;
        this.store = store;
        this.credits = credits;
        this.clock = clock;
        this.ledger = new TransactionTemplate(transactionManager);
        this.ledger.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // MariaDB 기본값(REPEATABLE READ)에서도 잠금을 기다린 뒤 최신 합계를 읽는다.
        this.ledger.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        if (config.enabled() && config.problem() != null) {
            log.warn("event=ai_budget_closed reason={}", config.problem());
        }
    }

    /**
     * 승인된 외부 시험 몫을 요청을 받기 전에 원장에 적는다. 이미 등록된 선불 주기의 external 만 올리고, 주기를 새로 만들거나
     * 줄이지 않는다. 적지 못해도 기동은 되고 {@link #externalTestProblem} 이 예약을 모두 막는다.
     */
    @PostConstruct
    void reserveExternalTest() {
        if (config.problem() != null || config.externalTest() == 0) {
            return;
        }
        try {
            inLedger(this::raiseExternalTest);
            log.info("event=ai_budget_external_test_reserved");
        } catch (AiBudgetException e) {
            log.warn("event=ai_budget_external_test_closed reason={}", e.getReason());
        }
    }

    /**
     * 크레딧을 쓰지 않는 호출(확인된 소유자와 그 샌드박스) 한 번의 최대 비용을 예약한다. 금액 한도는 똑같이 적용한다.
     * 재시도는 새 requestId 로 다시 예약해야 한다.
     *
     * @param requestId 서버가 만든 소문자 UUID. 한 번 쓴 값은 주기가 바뀌어도 거절한다.
     * @param pool      MEMBER 또는 TRAINER
     * @param feature   ROUTINE, DIET, WORKOUT, SUPPLEMENT
     * @throws AiBudgetException 예약하지 못했을 때. 이때는 모델을 호출하지 않는다.
     */
    public BudgetHold reserve(String requestId, String pool, String feature) {
        return reserveFor(null, requestId, pool, feature);
    }

    /**
     * 최대 비용과 함께 이 트레이너의 크레딧도 묶는다. 둘 중 하나라도 모자라면 아무것도 묶지 않는다.
     *
     * @param trainerId 크레딧을 내는 트레이너. 비어 있으면 무료로 보지 않고 거절한다.
     * @throws AiBudgetException 예약하지 못했을 때. 크레딧이 모자라면 CREDIT_LIMIT
     */
    public BudgetHold reserve(String requestId, String pool, String feature, String trainerId) {
        if (trainerId == null || trainerId.isBlank()) {
            throw new AiBudgetException(BudgetBlock.INVALID_REQUEST);
        }
        return reserveFor(trainerId, requestId, pool, feature);
    }

    /** 이 requestId 로 이미 예약했는지. 잠그지 않고 보므로 참고용이고, 중복은 reserve 가 막는다. */
    public boolean requestUsed(String requestId) {
        requireUuid(requestId);
        try {
            return store.requestUsed(requestId);
        } catch (DataAccessException e) {
            throw unavailable(e);
        }
    }

    private BudgetHold reserveFor(String trainerId, String requestId, String pool, String feature) {
        if (config.problem() != null) {
            throw new AiBudgetException(config.problem());
        }
        BudgetPool budgetPool = BudgetPool.of(pool)
            .orElseThrow(() -> new AiBudgetException(BudgetBlock.INVALID_REQUEST));
        requireUuid(requestId);
        FeaturePlan plan = config.plan(feature)
            .orElseThrow(() -> new AiBudgetException(BudgetBlock.FEATURE_UNAVAILABLE));

        String reservationId = UUID.randomUUID().toString();
        inLedger(() -> hold(reservationId, requestId, trainerId, budgetPool, plan));
        return new BudgetHold(reservationId, plan.model(), plan.maxInput(), plan.maxOutput());
    }

    /**
     * 예약을 영수증으로 닫는다. SETTLED 는 예약 당시 단가로 정산하고 UNUSED 는 예약을 푼다. 그 밖의 값, 빠진 수량, 상한을 넘은
     * 수량은 UNKNOWN 으로 보고 예약액 전체를 계속 차감한다. 기능을 끄거나 주기가 끝난 뒤에도 정산할 수 있다.
     *
     * <p>같은 영수증을 다시 보내면 아무 일도 없다. 이미 닫힌 예약에 다른 영수증이 오면 어느 쪽도 믿지 않고 UNKNOWN 으로 되돌린다.
     *
     * @throws AiBudgetException 없는 예약이거나 저장하지 못했을 때. 저장하지 못한 예약은 그대로 묶여 있다.
     */
    public void settle(String reservationId, String usage, Integer inputTokens, Integer outputTokens) {
        requireUuid(reservationId);
        inLedger(() -> close(reservationId, usage, inputTokens, outputTokens));
    }

    AdminAiBudget adminView() {
        BudgetCycle configured = config.cycle();
        if (configured == null) {
            return AdminAiBudget.unconfirmed(config);
        }
        try {
            List<BudgetCycle> stored = store.cycles();
            Optional<BudgetBlock> closed = Optional.ofNullable(config.problem())
                .or(() -> store.lockable() ? Optional.empty() : Optional.of(BudgetBlock.LEDGER_UNAVAILABLE))
                .or(() -> cycleProblem(stored, clock.instant()))
                .or(() -> externalTestProblem(stored));
            return AdminAiBudget.of(config,
                new BudgetPosition(currentCycle(stored), store.uses(configured.id())), closed);
        } catch (DataAccessException | TransactionException e) {
            throw unavailable(e);
        }
    }

    /** 늘어나는 만큼이 두 풀의 정산액과 풀리지 않은 예약을 모두 뺀 남은 금액 안에 들 때만 올린다. */
    private Optional<BudgetBlock> raiseExternalTest() {
        store.lock();
        List<BudgetCycle> stored = store.cycles();
        Optional<BudgetBlock> problem = cycleProblem(stored, clock.instant());
        if (problem.isPresent()) {
            return problem;
        }
        Optional<BudgetCycle> row = find(stored, config.cycle().id());
        if (row.isEmpty()) {
            return Optional.of(BudgetBlock.CYCLE_CONFLICT);
        }
        BudgetCycle cycle = row.get();
        long added = config.externalTest() - cycle.external();
        if (added > AiBudgetConfig.prepaidRoom(new BudgetPosition(cycle, store.uses(cycle.id())))) {
            return Optional.of(BudgetBlock.CYCLE_CONFLICT);
        }
        store.raiseExternal(cycle.withExternal(config.externalTest()));
        return Optional.empty();
    }

    /**
     * 거절도 값으로 돌려준다. 예외로 되돌리면 방금 올린 외부 사용분이나 등록한 주기까지 사라진다.
     *
     * @param trainerId 크레딧을 내는 트레이너. 크레딧을 쓰지 않는 호출이면 null
     */
    private Optional<BudgetBlock> hold(String reservationId, String requestId, String trainerId, BudgetPool pool,
                                       FeaturePlan plan) {
        store.lock();
        // 시각, 주기, 중복, 합계는 모두 잠금을 얻은 뒤의 값으로 판단한다.
        Instant now = clock.instant();
        List<BudgetCycle> stored = store.cycles();
        Optional<BudgetBlock> problem = cycleProblem(stored, now).or(() -> externalTestProblem(stored));
        if (problem.isPresent()) {
            return problem;
        }
        BudgetCycle cycle = currentCycle(stored);
        if (find(stored, cycle.id()).isPresent()) {
            store.raiseExternal(cycle);
        } else {
            store.insertCycle(cycle, now);
        }
        if (store.requestUsed(requestId)) {
            return Optional.of(BudgetBlock.DUPLICATE_REQUEST);
        }
        Optional<BudgetBlock> limit = config.check(new BudgetPosition(cycle, store.uses(cycle.id())), pool, plan);
        if (limit.isPresent()) {
            return limit;
        }
        if (trainerId != null && !credits.hold(reservationId, trainerId, plan.feature().name(), now)) {
            return Optional.of(BudgetBlock.CREDIT_LIMIT);
        }
        store.insertHold(reservationId, requestId, cycle.id(), pool, plan, now);
        return Optional.empty();
    }

    private Optional<BudgetBlock> close(
        String reservationId, String usage, Integer inputTokens, Integer outputTokens) {
        store.lock();
        Optional<BudgetReservation> found = store.reservation(reservationId);
        if (found.isEmpty()) {
            return Optional.of(BudgetBlock.RESERVATION_NOT_FOUND);
        }
        Outcome before = found.get().outcome();
        Outcome receipt = found.get().read(usage, inputTokens, outputTokens);
        // A duplicate request can return before calling the model even if the first request reached it.
        if (receipt.status() == Status.UNUSED && store.dispatched(reservationId)) {
            receipt = Outcome.UNKNOWN;
        }
        if (before.status() == Status.HELD) {
            if (receipt.status() == Status.UNKNOWN) {
                log.warn("event=ai_budget_receipt_unknown");
            }
            close(reservationId, receipt);
        } else if (before.status() != Status.UNKNOWN && !before.equals(receipt)) {
            log.warn("event=ai_budget_receipt_conflict");
            close(reservationId, Outcome.UNKNOWN);
        }
        return Optional.empty();
    }

    /** 크레딧은 모델을 부르지 않았다고 확인됐을 때만 돌려준다. 확인하지 못했으면 금액처럼 쓴 것으로 본다. */
    private void close(String reservationId, Outcome outcome) {
        Instant now = clock.instant();
        store.close(reservationId, outcome, now);
        credits.close(reservationId, outcome.status() != Status.UNUSED, now);
    }

    /** 설정한 주기를 지금 쓸 수 없는 이유. 다른 이름으로 같은 기간을 다시 등록해 사용액을 0 으로 만들 수 없게 한다. */
    private Optional<BudgetBlock> cycleProblem(List<BudgetCycle> stored, Instant now) {
        BudgetCycle configured = config.cycle();
        if (now.isBefore(configured.startsAt())) {
            return Optional.of(BudgetBlock.CYCLE_NOT_STARTED);
        }
        if (!now.isBefore(configured.expiresAt().minus(EXPIRY_MARGIN))) {
            return Optional.of(BudgetBlock.CYCLE_EXPIRED);
        }
        boolean conflict = stored.stream().anyMatch(row -> row.id().equals(configured.id())
            ? !row.sameTerms(configured) : row.expiresAt().isAfter(configured.startsAt()));
        return conflict ? Optional.of(BudgetBlock.CYCLE_CONFLICT) : Optional.empty();
    }

    /** 설정한 외부 시험 몫이 원장에 아직 없으면 막는다. 기동 때의 기억이 아니라 저장된 값으로 판단한다. */
    private Optional<BudgetBlock> externalTestProblem(List<BudgetCycle> stored) {
        long reserved = find(stored, config.cycle().id()).map(BudgetCycle::external).orElse(0L);
        return reserved < config.externalTest() ? Optional.of(BudgetBlock.CYCLE_CONFLICT) : Optional.empty();
    }

    /** 이미 등록된 주기가 우선이고, 외부 사용분은 저장값과 설정값 중 큰 쪽을 쓴다. */
    private BudgetCycle currentCycle(List<BudgetCycle> stored) {
        BudgetCycle configured = config.cycle();
        return find(stored, configured.id())
            .map(row -> row.withExternal(Math.max(row.external(), configured.external())))
            .orElse(configured);
    }

    private static Optional<BudgetCycle> find(List<BudgetCycle> stored, String cycleId) {
        return stored.stream().filter(row -> row.id().equals(cycleId)).findFirst();
    }

    /** 커밋까지 끝난 뒤에만 정상 반환한다. */
    private void inLedger(Supplier<Optional<BudgetBlock>> work) {
        Optional<BudgetBlock> block;
        try {
            block = ledger.execute(status -> work.get());
        } catch (DuplicateKeyException e) {
            throw new AiBudgetException(BudgetBlock.DUPLICATE_REQUEST);
        } catch (DataAccessException | TransactionException e) {
            throw unavailable(e);
        }
        block.ifPresent(reason -> {
            throw new AiBudgetException(reason);
        });
    }

    /** DB 예외 메시지에는 값이 섞일 수 있어 종류만 남긴다. */
    private static AiBudgetException unavailable(RuntimeException e) {
        log.warn("event=ai_budget_ledger_unavailable type={}", e.getClass().getSimpleName());
        return new AiBudgetException(BudgetBlock.LEDGER_UNAVAILABLE);
    }

    private static void requireUuid(String value) {
        if (value == null || !value.matches(UUID_TEXT)) {
            throw new AiBudgetException(BudgetBlock.INVALID_REQUEST);
        }
    }
}
