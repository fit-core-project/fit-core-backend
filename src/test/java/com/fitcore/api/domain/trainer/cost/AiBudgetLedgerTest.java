package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.fitcore.api.domain.trainer.cost.BudgetFixture.SettableClock;
import com.fitcore.api.domain.trainer.cost.BudgetPosition.State;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;

/** V22 스크립트를 빈 H2 에 직접 적용하고 실제 커밋과 잠금으로 확인한다. 네트워크나 키는 쓰지 않는다. */
class AiBudgetLedgerTest {
    private static final String UNKNOWN_ID = "00000000-0000-0000-0000-000000000000";

    private final SettableClock clock = new SettableClock(BudgetFixture.START.plus(Duration.ofDays(3)));
    private DriverManagerDataSource dataSource;
    private java.sql.Connection schemaConnection;
    private JdbcTemplate jdbc;

    @BeforeEach
    void createLedger() throws java.sql.SQLException {
        dataSource = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        ResourceDatabasePopulator schema =
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V22__ai_budget.sql"),
                new ClassPathResource("db/migration/V23__ai_dispatch_claims.sql"));
        schema.setSqlScriptEncoding("UTF-8");
        // H2 2.4 retains the session that compiled the IN checks. Keep only this DDL session
        // alive while the actual reservation transactions use their own independent connections.
        schemaConnection = dataSource.getConnection();
        schema.populate(schemaConnection);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterEach
    void dropLedger() throws java.sql.SQLException {
        try (var connection = schemaConnection; var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    // ---------------------------------------------------------------- 닫힘

    @Test
    void disabledOrUnverifiedServiceWritesNothing() {
        assertBlocked(BudgetBlock.DISABLED, () -> reserve(service("enabled", "false"), "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.UNVERIFIED, () -> reserve(service("evidence.usage", "false"), "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.CONFIG_INVALID, () -> reserve(service("cycle.expires-at", ""), "MEMBER", "DIET"));

        assertThat(rows("ai_budget_cycles")).isZero();
        assertThat(rows("ai_budget_reservations")).isZero();
    }

    @Test
    void untrustedArgumentsAreRejected() {
        AiBudgetService service = service();
        for (String id : new String[] {null, "", "1", "ABCDEF00-0000-4000-8000-000000000000",
            " " + UUID.randomUUID()}) {
            assertBlocked(BudgetBlock.INVALID_REQUEST, () -> service.reserve(id, "MEMBER", "DIET"));
            assertBlocked(BudgetBlock.INVALID_REQUEST, () -> service.settle(id, "UNUSED", null, null));
        }
        for (String pool : new String[] {null, "", "member", "QA", "RESERVE"}) {
            assertBlocked(BudgetBlock.INVALID_REQUEST, () -> reserve(service, pool, "DIET"));
        }
        for (String feature : new String[] {null, "", "diet", "IMAGE", "STT"}) {
            assertBlocked(BudgetBlock.FEATURE_UNAVAILABLE, () -> reserve(service, "MEMBER", feature));
        }
        assertThat(rows("ai_budget_reservations")).isZero();
    }

    @Test
    void cycleIsOpenOnlyBetweenItsStartAndTheMarginBeforeExpiry() {
        AiBudgetService service = service();
        clock.set(BudgetFixture.START.minusSeconds(1));
        assertBlocked(BudgetBlock.CYCLE_NOT_STARTED, () -> reserve(service, "MEMBER", "DIET"));
        clock.set(BudgetFixture.START);
        reserve(service, "MEMBER", "DIET");
        clock.set(BudgetFixture.EXPIRY.minus(AiBudgetService.EXPIRY_MARGIN).minusSeconds(1));
        reserve(service, "MEMBER", "DIET");
        clock.set(BudgetFixture.EXPIRY.minus(AiBudgetService.EXPIRY_MARGIN));
        assertBlocked(BudgetBlock.CYCLE_EXPIRED, () -> reserve(service, "MEMBER", "DIET"));

        assertThat(service.adminView().state()).isEqualTo(State.OFF);
        assertThat(service.adminView().blockReason()).isEqualTo(BudgetBlock.CYCLE_EXPIRED);
        assertThat(service.adminView().remainingUsd()).isEqualTo("0.00");
    }

    /** 잠금을 기다리는 사이 만료되면 기다리기 전의 시각으로 통과하지 않는다. */
    @Test
    void expiryIsCheckedAfterWaitingForTheLock() throws Exception {
        AiBudgetService service = service();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection blocker = dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE").next();
            Future<Object> waiting = executor.submit(() -> attempt(service, UUID.randomUUID().toString(), "MEMBER"));
            Thread.sleep(300);
            assertThat(waiting.isDone()).isFalse();

            clock.set(BudgetFixture.EXPIRY);
            blocker.commit();

            assertThat(waiting.get(20, TimeUnit.SECONDS)).isEqualTo(BudgetBlock.CYCLE_EXPIRED);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void ledgerFailureBlocksInsteadOfPassing() {
        AiBudgetService service = service();
        BudgetHold hold = reserve(service, "MEMBER", "DIET");
        jdbc.update("DELETE FROM ai_budget_lock");

        assertBlocked(BudgetBlock.LEDGER_UNAVAILABLE, () -> reserve(service, "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.LEDGER_UNAVAILABLE, () -> service.settle(hold.reservationId(), "UNUSED", null, null));

        AdminAiBudget view = service.adminView();
        assertThat(view.heldUsd()).isEqualTo("1.00");
        assertThat(view.remainingUsd()).isEqualTo("0.00");
        assertThat(view.state()).isEqualTo(State.OFF);
        assertThat(view.blockReason()).isEqualTo(BudgetBlock.LEDGER_UNAVAILABLE);
    }

    // ---------------------------------------------------------------- 예약과 정산

    @Test
    void holdCarriesTheConfiguredModelAndCapsAndSurvivesARestart() {
        BudgetHold hold = reserve(service(), "MEMBER", "DIET");

        assertThat(hold.model()).isEqualTo("synthetic-model");
        assertThat(hold.maxInput()).isEqualTo(1000);
        assertThat(hold.maxOutput()).isEqualTo(1000);
        assertThat(service().adminView().heldUsd()).isEqualTo("1.00");
        clock.set(clock.instant().plus(Duration.ofDays(20)));
        assertThat(service().adminView().heldUsd()).isEqualTo("1.00");
    }

    @Test
    void settlementUsesThePriceAtReservationTimeEvenWhenTurnedOffOrExpired() {
        BudgetHold hold = reserve(service(), "MEMBER", "DIET");
        clock.set(BudgetFixture.EXPIRY.plus(Duration.ofDays(1)));

        service("enabled", "false", "features.diet.input-usd-per-million", "1")
            .settle(hold.reservationId(), "SETTLED", 100, 10);

        // 100 * 250 + 10 * 750 = 32,500 (백만분의 1달러)
        AdminAiBudget view = service().adminView();
        assertThat(view.committedUsd()).isEqualTo("0.0325");
        assertThat(view.heldUsd()).isEqualTo("0.00");
    }

    @Test
    void unusedReservationIsReleased() {
        AiBudgetService service = service();
        service.settle(reserve(service, "TRAINER", "DIET").reservationId(), "UNUSED", null, null);

        assertThat(service.adminView().heldUsd()).isEqualTo("0.00");
        assertThat(service.adminView().committedUsd()).isEqualTo("0.00");
    }

    @ParameterizedTest
    @CsvSource(value = {
        "UNKNOWN, NULL, NULL", "UNKNOWN, 1, 1", "NULL, 1, 1", "'', 1, 1", "settled, 1, 1", "FREE, NULL, NULL",
        "SETTLED, NULL, 1", "SETTLED, 1, NULL", "SETTLED, 0, 1", "SETTLED, 1, 0", "SETTLED, -1, 1",
        "SETTLED, 1001, 1", "SETTLED, 1, 1001", "SETTLED, 2147483647, 2147483647", "UNUSED, 1, 1", "UNUSED, 0, NULL"
    }, nullValues = "NULL")
    void doubtfulReceiptKeepsTheWholeReservation(String usage, Integer input, Integer output) {
        AiBudgetService service = service();
        BudgetHold hold = reserve(service, "MEMBER", "DIET");

        service.settle(hold.reservationId(), usage, input, output);
        assertThat(service.adminView().heldUsd()).isEqualTo("1.00");

        // 나중에 온 영수증으로도 풀지 않는다.
        service.settle(hold.reservationId(), "SETTLED", 1, 1);
        service.settle(hold.reservationId(), "UNUSED", null, null);
        assertThat(service.adminView().heldUsd()).isEqualTo("1.00");
        assertThat(service.adminView().committedUsd()).isEqualTo("0.00");
    }

    @Test
    void repeatedReceiptChangesNothingAndAConflictingOneRestoresTheHold() {
        AiBudgetService service = service();
        BudgetHold settled = reserve(service, "MEMBER", "DIET");
        service.settle(settled.reservationId(), "SETTLED", 100, 10);
        service.settle(settled.reservationId(), "SETTLED", 100, 10);
        assertThat(service.adminView().committedUsd()).isEqualTo("0.0325");

        service.settle(settled.reservationId(), "SETTLED", 100, 11);
        assertThat(service.adminView().committedUsd()).isEqualTo("0.00");
        assertThat(service.adminView().heldUsd()).isEqualTo("1.00");

        BudgetHold unused = reserve(service, "MEMBER", "DIET");
        service.settle(unused.reservationId(), "UNUSED", null, null);
        service.settle(unused.reservationId(), "SETTLED", 1, 1);
        assertThat(service.adminView().heldUsd()).isEqualTo("2.00");
    }

    @Test
    void unknownReservationCannotBeSettled() {
        assertBlocked(BudgetBlock.RESERVATION_NOT_FOUND, () -> service().settle(UNKNOWN_ID, "UNUSED", null, null));
    }

    @Test
    void requestIdWorksOnceEvenAfterItsReservationIsClosed() {
        AiBudgetService service = service();
        String requestId = UUID.randomUUID().toString();
        BudgetHold hold = service.reserve(requestId, "MEMBER", "DIET");
        assertBlocked(BudgetBlock.DUPLICATE_REQUEST, () -> service.reserve(requestId, "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.DUPLICATE_REQUEST, () -> service.reserve(requestId, "TRAINER", "WORKOUT"));
        service.settle(hold.reservationId(), "UNUSED", null, null);
        assertBlocked(BudgetBlock.DUPLICATE_REQUEST, () -> service.reserve(requestId, "MEMBER", "DIET"));

        assertThat(rows("ai_budget_reservations")).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 상한

    /** 시작 사용률 30%. 최대 비용 1달러를 더한 값이 기준에 정확히 닿아도 막는다. */
    @ParameterizedTest
    @CsvSource(value = {
        "39.99, OK, NULL, NULL", "40.00, WARN, NULL, NULL",
        "53.99, WARN, NULL, NULL", "54.00, LIMIT, HIGH_COST_LIMIT, NULL", "55.00, LIMIT, HIGH_COST_LIMIT, NULL",
        "63.99, LIMIT, HIGH_COST_LIMIT, NULL", "64.00, STOP, CYCLE_STOP, CYCLE_STOP", "99.00, STOP, CYCLE_STOP, CYCLE_STOP"
    }, nullValues = "NULL")
    void thresholdsIncludeTheReservationBeingMade(
        String external, State state, BudgetBlock highCost, BudgetBlock workout) {
        AiBudgetService service = service("cycle.external-usd", external);

        assertThat(service.adminView().state()).isEqualTo(state);
        for (String feature : List.of("ROUTINE", "DIET", "SUPPLEMENT")) {
            releaseAfterChecking(service, feature, highCost);
        }
        releaseAfterChecking(service, "WORKOUT", workout);
    }

    @Test
    void poolLimitComesBeforeTheTotalAndLeavesTheOtherPoolOpen() {
        AiBudgetService service = service("cycle.trainer-limit-usd", "2");
        reserve(service, "TRAINER", "DIET");
        reserve(service, "TRAINER", "DIET");
        assertBlocked(BudgetBlock.POOL_LIMIT, () -> reserve(service, "TRAINER", "DIET"));
        reserve(service, "MEMBER", "DIET");

        AdminAiBudget view = service.adminView();
        assertThat(view.state()).isEqualTo(State.OK);
        assertThat(view.blockReason()).isEqualTo(BudgetBlock.POOL_LIMIT);
        assertThat(view.pools().get(1).remainingUsd()).isEqualTo("0.00");

        // 합계도 함께 막힌 상태에서는 풀 상한을 먼저 알린다.
        AiBudgetService stopped = service("cycle.trainer-limit-usd", "2", "cycle.external-usd", "70");
        assertBlocked(BudgetBlock.POOL_LIMIT, () -> reserve(stopped, "TRAINER", "DIET"));
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(stopped, "MEMBER", "DIET"));
    }

    @Test
    void fullPoolsLeaveNothingAvailableEvenWhenTheTotalIsLow() {
        AiBudgetService service = service("cycle.member-limit-usd", "1", "cycle.trainer-limit-usd", "1");
        assertThat(service.adminView().remainingUsd()).isEqualTo("2.00");
        reserve(service, "MEMBER", "DIET");
        reserve(service, "TRAINER", "DIET");

        AdminAiBudget view = service.adminView();
        assertThat(view.usedPercent()).isEqualByComparingTo("32");
        assertThat(view.remainingUsd()).isEqualTo("0.00");
        assertThat(view.state()).isEqualTo(State.STOP);
        assertThat(view.blockReason()).isEqualTo(BudgetBlock.POOL_LIMIT);
    }

    /** 회원 60, 트레이너 10 을 다 채우기 전에 합계 95% 가 먼저 막고, 개발·평가 20 과 예비 10 은 손대지 못한다. */
    @Test
    void qaAndReserveMoneyIsNeverLentToThePools() {
        AiBudgetService service = service();
        for (int i = 0; i < 60; i++) {
            reserve(service, "MEMBER", i < 50 ? "ROUTINE" : "WORKOUT");
        }
        assertBlocked(BudgetBlock.POOL_LIMIT, () -> reserve(service, "MEMBER", "WORKOUT"));
        for (int i = 0; i < 4; i++) {
            reserve(service, "TRAINER", "WORKOUT");
        }
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "TRAINER", "WORKOUT"));

        AdminAiBudget view = service.adminView();
        assertThat(view.heldUsd()).isEqualTo("64.00");
        assertThat(view.qaHeldUsd()).isEqualTo("20.00");
        assertThat(view.reserveUsd()).isEqualTo("10.00");
        assertThat(view.usedPercent()).isEqualByComparingTo("94");
        assertThat(view.remainingUsd()).isEqualTo("0.999999");
        assertThat(view.pools().get(1).remainingUsd()).isEqualTo("0.999999");
        assertThat(view.state()).isEqualTo(State.STOP);
    }

    // ---------------------------------------------------------------- 주기

    /** 상한보다 낮게 등록해 두어, 한 값만 바꾼 설정이 그 자체로는 모두 올바르다. */
    @ParameterizedTest
    @CsvSource({
        "cycle.member-limit-usd, 51", "cycle.trainer-limit-usd, 8", "cycle.qa-held-usd, 21", "cycle.reserve-usd, 11",
        "cycle.grant-usd, 99", "cycle.expires-at, 2027-01-02T00:00:00Z", "cycle.starts-at, 2026-12-02T00:00:00Z",
        // 같은 지급을 다른 이름으로 다시 등록해 사용액을 0 으로 만드는 경우
        "cycle.id, synthetic-grant-2"
    })
    void registeredCycleCannotBeEditedOrRenamed(String key, String value) {
        AiBudgetService original = service("cycle.member-limit-usd", "50", "cycle.trainer-limit-usd", "9");
        reserve(original, "MEMBER", "DIET");
        AiBudgetService edited = service("cycle.member-limit-usd", "50", "cycle.trainer-limit-usd", "9", key, value);

        assertBlocked(BudgetBlock.CYCLE_CONFLICT, () -> reserve(edited, "MEMBER", "DIET"));
        assertThat(edited.adminView().state()).isEqualTo(State.OFF);
        assertThat(edited.adminView().blockReason()).isEqualTo(BudgetBlock.CYCLE_CONFLICT);
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
        reserve(original, "MEMBER", "DIET");
    }

    @Test
    void externalSpendingOnlyGoesUpEvenWhenTheRequestIsBlocked() {
        reserve(service("cycle.external-usd", "5"), "MEMBER", "DIET");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service("cycle.external-usd", "70"), "MEMBER", "DIET"));

        AiBudgetService lowered = service("cycle.external-usd", "0");
        assertThat(lowered.adminView().externalUsd()).isEqualTo("70.00");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(lowered, "MEMBER", "DIET"));
    }

    @Test
    void nextCycleStartsWithoutRolloverAndRemembersOldRequestIds() {
        String requestId = UUID.randomUUID().toString();
        BudgetHold old = service().reserve(requestId, "MEMBER", "DIET");
        clock.set(BudgetFixture.EXPIRY);
        AiBudgetService next = service("cycle.id", "synthetic-grant-2",
            "cycle.starts-at", "2027-01-01T00:00:00Z", "cycle.expires-at", "2027-02-01T00:00:00Z");

        assertBlocked(BudgetBlock.DUPLICATE_REQUEST, () -> next.reserve(requestId, "MEMBER", "DIET"));
        assertThat(next.adminView().heldUsd()).isEqualTo("0.00");
        assertThat(next.adminView().grantUsd()).isEqualTo("100.00");
        reserve(next, "MEMBER", "DIET");
        next.settle(old.reservationId(), "SETTLED", 1000, 1000);
        assertThat(next.adminView().committedUsd()).isEqualTo("0.00");
        assertBlocked(BudgetBlock.CYCLE_EXPIRED, () -> reserve(service(), "MEMBER", "DIET"));
    }

    // ---------------------------------------------------------------- 동시성: 서버 두 대를 흉내 낸다

    @Test
    void concurrentRequestsNeverPassThePoolLimit() throws Exception {
        List<AiBudgetService> servers = List.of(service(), service());

        List<Object> results = race(24, i -> () ->
            attempt(servers.get(i % 2), UUID.randomUUID().toString(), "TRAINER"));

        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(10);
        assertThat(results).filteredOn(BudgetBlock.POOL_LIMIT::equals).hasSize(14);
        assertThat(service().adminView().heldUsd()).isEqualTo("10.00");
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"DIET,49,HIGH_COST_LIMIT,84", "WORKOUT,59,CYCLE_STOP,94"})
    void concurrentRequestsFromBothPoolsNeverReachTheStopLine(
        String feature, String external, BudgetBlock reason, String percent) throws Exception {
        String[] nearStop = {"cycle.external-usd", external};
        List<AiBudgetService> servers = List.of(service(nearStop), service(nearStop));

        List<Object> results = race(16, i -> () ->
            attempt(servers.get(i % 2), UUID.randomUUID().toString(), i % 4 < 2 ? "MEMBER" : "TRAINER", feature));

        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(5);
        assertThat(results).filteredOn(reason::equals).hasSize(11);
        assertThat(service(nearStop).adminView().usedPercent()).isEqualByComparingTo(percent);
    }

    @Test
    void simultaneousRetriesOfOneRequestReserveOnce() throws Exception {
        List<AiBudgetService> servers = List.of(service(), service());
        String requestId = UUID.randomUUID().toString();

        List<Object> results = race(8, i -> () -> attempt(servers.get(i % 2), requestId, "MEMBER"));

        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(1);
        assertThat(results).filteredOn(BudgetBlock.DUPLICATE_REQUEST::equals).hasSize(7);
        assertThat(service().adminView().heldUsd()).isEqualTo("1.00");
    }

    @Test
    void serversWithDifferentCycleNamesCannotBothOpenTheGrant() throws Exception {
        List<AiBudgetService> servers = List.of(service(), service("cycle.id", "synthetic-grant-2"));

        List<Object> results = race(8, i -> () ->
            attempt(servers.get(i % 2), UUID.randomUUID().toString(), "MEMBER"));

        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(4);
        assertThat(results).filteredOn(BudgetBlock.CYCLE_CONFLICT::equals).hasSize(4);
    }

    // ---------------------------------------------------------------- 관리자 화면

    @Test
    void adminViewIsClosedAndEmptyWithoutAVerifiedCycle() {
        for (AiBudgetService service : List.of(service("evidence.cycle", "false"), service("cycle.id", ""),
            service("enabled", "false", "evidence.cycle", "false"))) {
            AdminAiBudget view = service.adminView();
            assertThat(view.state()).isEqualTo(State.OFF);
            assertThat(view.blockReason()).isNotNull();
            assertThat(view.cycleId()).isNull();
            assertThat(view.expiresAt()).isNull();
            assertThat(view.grantUsd()).isEqualTo("0.00");
            assertThat(view.remainingUsd()).isEqualTo("0.00");
            assertThat(view.pools()).extracting(AdminAiBudget.Pool::pool).containsExactly("MEMBER", "TRAINER");
        }
    }

    @Test
    void adminViewOfTheCurrentGrantCountsEverythingAlreadyTaken() {
        AiBudgetService service = service(
            "cycle.grant-usd", "53", "cycle.external-usd", "2.79", "cycle.qa-held-usd", "15",
            "cycle.reserve-usd", "5.30", "cycle.member-limit-usd", "28.02", "cycle.trainer-limit-usd", "4.67");

        AdminAiBudget view = service.adminView();

        // 53 의 95% 는 50.35, 이미 묶인 금액은 5.30 + 15 + 2.79 = 23.09
        assertThat(view.remainingUsd()).isEqualTo("27.259999");
        assertThat(view.usedPercent()).isEqualByComparingTo("43.56");
        assertThat(view.state()).isEqualTo(State.OK);
        assertThat(view.blockReason()).isNull();
        assertThat(view.pools().get(0).limitUsd()).isEqualTo("28.02");
        assertThat(view.pools().get(0).remainingUsd()).isEqualTo("27.259999");
        assertThat(view.pools().get(1).remainingUsd()).isEqualTo("4.67");
    }

    // ---------------------------------------------------------------- helpers

    private AiBudgetService service(String... overrides) {
        return new AiBudgetService(BudgetFixture.config(overrides), new AiBudgetStore(jdbc),
            mock(TrainerCreditLedger.class), new DataSourceTransactionManager(dataSource), clock);
    }

    private static BudgetHold reserve(AiBudgetService service, String pool, String feature) {
        return service.reserve(UUID.randomUUID().toString(), pool, feature);
    }

    /** 성공하면 BudgetHold, 막히면 BudgetBlock. */
    private static Object attempt(AiBudgetService service, String requestId, String pool) {
        return attempt(service, requestId, pool, "DIET");
    }

    private static Object attempt(AiBudgetService service, String requestId, String pool, String feature) {
        try {
            return service.reserve(requestId, pool, feature);
        } catch (AiBudgetException e) {
            return e.getReason();
        }
    }

    private static void releaseAfterChecking(AiBudgetService service, String feature, BudgetBlock expected) {
        if (expected == null) {
            service.settle(reserve(service, "MEMBER", feature).reservationId(), "UNUSED", null, null);
        } else {
            assertBlocked(expected, () -> reserve(service, "MEMBER", feature));
        }
    }

    private static List<Object> race(int threads, IntFunction<Supplier<Object>> work) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Supplier<Object> task = work.apply(i);
                futures.add(executor.submit(() -> {
                    start.await();
                    return task.get();
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void assertBlocked(BudgetBlock reason, ThrowingCallable call) {
        AiBudgetException thrown = catchThrowableOfType(AiBudgetException.class, call);
        assertThat(thrown).isNotNull();
        assertThat(thrown.getReason()).isEqualTo(reason);
    }

    private int rows(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }
}
