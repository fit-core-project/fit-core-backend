package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.cost.BudgetFixture.SettableClock;
import com.fitcore.api.domain.trainer.cost.BudgetPosition.State;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiException;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 선불 방식의 원장. V22·V23 스크립트를 적용한 격리 H2 에서 실제 커밋과 잠금으로 확인한다. 네트워크와 키는 쓰지 않고,
 * 단가는 호출 한 번이 정확히 1달러가 되는 합성 값이다. 시각은 고정 시계라 실행하는 날짜와 상관없다.
 */
class AiBudgetPrepaidLedgerTest {
    private static final String CYCLE_ID = "fitcore-prepaid-20261229";
    private static final String AMOUNT = "prepaid.available-usd";
    private static final String TEST_AMOUNT = "prepaid.external-test-reservation-usd";
    /** WORKOUT 한 번을 0.08달러로 낮춘다. 44.08 을 1달러 44번과 0.08달러 한 번으로 정확히 채울 수 있다. */
    private static final String[] EIGHT_CENT_WORKOUT =
        {"features.workout.max-input", "80", "features.workout.max-output", "80"};
    private static final Instant NEW_YEAR = Instant.parse("2027-01-01T00:00:00Z");
    private static final Instant DEADLINE = Instant.parse("2027-01-12T15:00:00Z");

    private final SettableClock clock = new SettableClock(Instant.parse("2026-12-30T00:00:00Z"));
    private DriverManagerDataSource dataSource;
    private Connection schemaConnection;
    private JdbcTemplate jdbc;

    @BeforeEach
    void createLedger() throws SQLException {
        dataSource = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        ResourceDatabasePopulator schema =
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V22__ai_budget.sql"),
                new ClassPathResource("db/migration/V23__ai_dispatch_claims.sql"));
        schema.setSqlScriptEncoding("UTF-8");
        // AiBudgetLedgerTest 와 같은 이유로 DDL 세션을 끝까지 열어 둔다.
        schemaConnection = dataSource.getConnection();
        schema.populate(schemaConnection);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterEach
    void dropLedger() throws SQLException {
        try (var connection = schemaConnection; var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    // ---------------------------------------------------------------- 닫힘과 기간

    @Test
    void closedPrepaidWritesNothing() {
        assertBlocked(BudgetBlock.DISABLED, () -> reserve(prepaid("enabled", "false"), "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.UNVERIFIED,
            () -> reserve(prepaid("evidence.autoreload-disabled", "false"), "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.CONFIG_INVALID, () -> reserve(prepaid("mode", "prepaid"), "MEMBER", "DIET"));
        for (String amount : new String[] {null, "", "0", "44.09", "55.10"}) {
            assertBlocked(BudgetBlock.CONFIG_INVALID, () -> reserve(prepaid(AMOUNT, amount), "MEMBER", "DIET"));
        }

        assertThat(rows("ai_budget_cycles")).isZero();
        assertThat(rows("ai_budget_reservations")).isZero();
    }

    @ParameterizedTest
    @CsvSource(value = {
        "2026-12-28T23:59:59Z, CYCLE_NOT_STARTED", "2026-12-29T00:00:00Z, NULL", "2026-12-31T23:59:59Z, NULL",
        "2027-01-01T00:00:00Z, NULL", "2027-01-12T14:49:59Z, NULL",
        // 기존의 만료 10분 전 차단이 그대로 있어 마감 전에 보낸 호출이 마감 뒤에 청구되지 않는다.
        "2027-01-12T14:50:00Z, CYCLE_EXPIRED", "2027-01-12T14:59:59Z, CYCLE_EXPIRED",
        "2027-01-12T15:00:00Z, CYCLE_EXPIRED", "2027-02-01T00:00:00Z, CYCLE_EXPIRED"
    }, nullValues = "NULL")
    void opensOnlyInsideTheApprovedPeriod(Instant now, BudgetBlock expected) {
        clock.set(now);
        AiBudgetService service = prepaid();
        if (expected == null) {
            reserve(service, "MEMBER", "DIET");
            assertThat(service.adminView().blockReason()).isNull();
        } else {
            assertBlocked(expected, () -> reserve(service, "MEMBER", "DIET"));
            assertThat(service.adminView().state()).isEqualTo(State.OFF);
            assertThat(service.adminView().remainingUsd()).isEqualTo("0.00");
            assertThat(rows("ai_budget_reservations")).isZero();
        }
    }

    /** 잠금을 기다리는 사이 마감이 지나면 기다리기 전의 시각으로 통과하지 않는다. */
    @Test
    void deadlineIsCheckedAfterWaitingForTheLock() throws Exception {
        AiBudgetService service = prepaid();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection blocker = dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE").next();
            Future<Object> waiting = executor.submit(() -> attempt(service, "MEMBER", "DIET"));
            Thread.sleep(300);
            assertThat(waiting.isDone()).isFalse();

            clock.set(DEADLINE);
            blocker.commit();

            assertThat(waiting.get(20, TimeUnit.SECONDS)).isEqualTo(BudgetBlock.CYCLE_EXPIRED);
        } finally {
            executor.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- 상한

    /** 85%(37.468)와 95%(41.876)를 지나 마지막 센트까지 MEMBER 하나로 쓸 수 있고, 그다음은 가장 싼 호출도 막힌다. */
    @ParameterizedTest
    @ValueSource(strings = {"ROUTINE", "DIET", "SUPPLEMENT"})
    void memberCanUseTheWholeCeilingButNeverMore(String feature) {
        AiBudgetService service = prepaid(EIGHT_CENT_WORKOUT);
        for (int i = 0; i < 44; i++) {
            reserve(service, "MEMBER", feature);
        }
        // 0.08 이 남았다. 최대 비용이 1달러인 호출은 실제로 더 싸게 끝날 수 있어도 보내지 않는다.
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "MEMBER", feature));
        assertThat(service.adminView().state()).isEqualTo(State.LIMIT);
        assertThat(service.adminView().blockReason()).isEqualTo(BudgetBlock.CYCLE_STOP);

        reserve(service, "MEMBER", "WORKOUT");
        assertThat(heldMicro()).isEqualTo(44_080_000);
        assertThat(service.adminView().usedPercent()).isEqualByComparingTo("100");
        assertThat(service.adminView().state()).isEqualTo(State.STOP);
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "MEMBER", "WORKOUT"));
        assertThat(heldMicro()).isEqualTo(44_080_000);
    }

    /** 어느 풀이 얼마를 썼든 남은 금액은 하나다. 다른 풀 이름으로 바꿔 불러도 더 쓸 수 없다. */
    @ParameterizedTest
    @CsvSource({"0, 44", "1, 43", "21, 23", "44, 0"})
    void bothPoolsDrawFromOneBalance(int trainer, int member) {
        AiBudgetService service = prepaid();
        for (int i = 0; i < trainer; i++) {
            reserve(service, "TRAINER", "DIET");
        }
        for (int i = 0; i < member; i++) {
            reserve(service, "MEMBER", "DIET");
        }
        for (String pool : List.of("MEMBER", "TRAINER")) {
            assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, pool, "WORKOUT"));
        }
        for (String pool : new String[] {"ADMIN", "OWNER", "QA", "member", "", null}) {
            assertBlocked(BudgetBlock.INVALID_REQUEST, () -> reserve(service, pool, "WORKOUT"));
        }
        assertThat(heldMicro()).isEqualTo(44_000_000);
    }

    @Test
    void aSmallerConfirmedAmountIsTheWholeLimit() {
        AiBudgetService service = prepaid(AMOUNT, "2.99");
        reserve(service, "MEMBER", "DIET");
        reserve(service, "TRAINER", "WORKOUT");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "MEMBER", "WORKOUT"));

        assertThat(service.adminView().grantUsd()).isEqualTo("2.99");
        assertThat(service.adminView().remainingUsd()).isEqualTo("0.99");
    }

    /** 정산되면 예약액과 실제 비용의 차이만 돌아오고, 정산액은 계속 합계에 남는다. */
    @Test
    void settledAndHeldCostCountTogether() {
        AiBudgetService service = prepaid(AMOUNT, "3");
        BudgetHold cheap = reserve(service, "MEMBER", "DIET");
        reserve(service, "MEMBER", "DIET");
        reserve(service, "TRAINER", "DIET");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "MEMBER", "DIET"));

        service.settle(cheap.reservationId(), "SETTLED", 100, 10); // 0.0325
        assertThat(service.adminView().remainingUsd()).isEqualTo("0.9675");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "MEMBER", "DIET"));
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, "TRAINER", "DIET"));
    }

    /** 원장 밖 사용분이 저장돼 있으면 선불에서도 먼저 뺀다. */
    @Test
    void storedExternalUseIsSubtracted() {
        reserve(prepaid(), "MEMBER", "DIET");
        jdbc.update("UPDATE ai_budget_cycles SET external_micro = 42080000");

        reserve(prepaid(), "MEMBER", "DIET");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(prepaid(), "MEMBER", "DIET"));
        assertThat(prepaid().adminView().remainingUsd()).isEqualTo("0.00");
    }

    /** 무료 지급 방식의 풀 상한과 85%·95% 선은 그대로다. */
    @Test
    void theGrantModeKeepsItsLines() {
        AiBudgetService grant = service(BudgetFixture.config());
        for (int i = 0; i < 10; i++) {
            reserve(grant, "TRAINER", "DIET");
        }
        assertBlocked(BudgetBlock.POOL_LIMIT, () -> reserve(grant, "TRAINER", "DIET"));
        for (int i = 0; i < 44; i++) {
            reserve(grant, "MEMBER", "DIET");
        }
        assertBlocked(BudgetBlock.HIGH_COST_LIMIT, () -> reserve(grant, "MEMBER", "DIET"));
        for (int i = 0; i < 10; i++) {
            reserve(grant, "MEMBER", "WORKOUT");
        }
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(grant, "MEMBER", "WORKOUT"));
    }

    /** 서버 두 대가 동시에 두 풀을 채워도 합계가 승인 금액을 넘지 않는다. */
    @Test
    void concurrentServersNeverPassTheSharedBalance() throws Exception {
        List<AiBudgetService> servers = List.of(prepaid(AMOUNT, "21.50"), prepaid(AMOUNT, "21.50"));
        int threads = 48;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        List<Object> results = new ArrayList<>();
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                AiBudgetService server = servers.get(i % 2);
                String pool = i % 3 == 0 ? "TRAINER" : "MEMBER";
                futures.add(executor.submit(() -> {
                    start.await();
                    return attempt(server, pool, "WORKOUT");
                }));
            }
            start.countDown();
            for (Future<Object> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(21);
        assertThat(results).filteredOn(result -> !(result instanceof BudgetHold))
            .hasSize(27).allMatch(reason -> reason == BudgetBlock.CYCLE_STOP);
        assertThat(heldMicro()).isEqualTo(21_000_000);
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 재시작, 날짜, 남은 설정

    @Test
    void holdsAndSettledCostSurviveRestartsAndTheNewYear() {
        AiBudgetService first = prepaid();
        for (int i = 0; i < 42; i++) {
            reserve(first, "MEMBER", "WORKOUT"); // 결과를 받지 못한 오래된 예약
        }
        first.settle(reserve(first, "MEMBER", "WORKOUT").reservationId(), "SETTLED", 1000, 1000);

        clock.set(NEW_YEAR);
        AiBudgetService restarted = prepaid();
        assertThat(restarted.adminView().heldUsd()).isEqualTo("42.00");
        assertThat(restarted.adminView().committedUsd()).isEqualTo("1.00");
        assertThat(restarted.adminView().remainingUsd()).isEqualTo("1.08");
        reserve(restarted, "MEMBER", "WORKOUT");
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(restarted, "MEMBER", "WORKOUT"));

        clock.set(DEADLINE.minusSeconds(3600));
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(prepaid(), "MEMBER", "WORKOUT"));
        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(prepaid(), "TRAINER", "WORKOUT"));
        assertThat(jdbc.queryForList("SELECT cycle_id FROM ai_budget_cycles", String.class)).containsExactly(CYCLE_ID);
    }

    /** 단가를 낮추거나 남은 cycle.* 를 바꿔 재시작해도 이미 묶인 금액은 줄지 않는다. */
    @Test
    void restartingWithOtherSettingsDoesNotReduceWhatIsAlreadyTaken() {
        for (int i = 0; i < 3; i++) {
            reserve(prepaid(AMOUNT, "3"), "TRAINER", "DIET");
        }
        AiBudgetService changed = prepaid(AMOUNT, "3.00", "cycle.id", "personal-20270114", "cycle.grant-usd", "100",
            "features.diet.input-usd-per-million", "0.1", "features.diet.output-usd-per-million", "0.1");

        assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(changed, "TRAINER", "DIET"));
        assertThat(changed.adminView().heldUsd()).isEqualTo("3.00");
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
    }

    /** 첫 예약 뒤에 금액을 바꾸면 올리든 내리든 닫힌다. 충전액을 더하거나 남은 잔액을 다시 적어 한도를 새로 만들 수 없다. */
    @Test
    void changingTheAmountAfterRegistrationCloses() {
        reserve(prepaid(AMOUNT, "23"), "MEMBER", "DIET");

        for (String amount : List.of("44.08", "23.01", "22")) {
            assertBlocked(BudgetBlock.CYCLE_CONFLICT, () -> reserve(prepaid(AMOUNT, amount), "MEMBER", "DIET"));
            assertThat(prepaid(AMOUNT, amount).adminView().grantUsd()).isEqualTo("23.00");
            assertThat(prepaid(AMOUNT, amount).adminView().remainingUsd()).isEqualTo("0.00");
        }
        reserve(prepaid(AMOUNT, "23.00"), "MEMBER", "DIET");
        assertThat(heldMicro()).isEqualTo(2_000_000);
    }

    /** 선불이 등록된 뒤 옛 설정의 서버가 떠도 같은 기간에 무료 지급 예산을 따로 열 수 없다. 정산은 어느 쪽이든 된다. */
    @Test
    void anOldGrantServerCannotOpenASecondBudgetNextToPrepaid() {
        BudgetHold hold = reserve(prepaid(), "MEMBER", "DIET");
        AiBudgetService old = service(BudgetFixture.config());

        assertBlocked(BudgetBlock.CYCLE_CONFLICT, () -> reserve(old, "MEMBER", "DIET"));
        assertThat(rows("ai_budget_reservations")).isEqualTo(1);

        old.settle(hold.reservationId(), "SETTLED", 100, 10);
        assertThat(prepaid().adminView().committedUsd()).isEqualTo("0.0325");
    }

    @Test
    void anOverlappingRegisteredGrantKeepsPrepaidClosed() {
        reserve(service(BudgetFixture.config()), "MEMBER", "DIET"); // 2026-12-01 ~ 2027-01-01

        assertBlocked(BudgetBlock.CYCLE_CONFLICT, () -> reserve(prepaid(), "MEMBER", "DIET"));
        assertThat(prepaid().adminView().blockReason()).isEqualTo(BudgetBlock.CYCLE_CONFLICT);
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
    }

    @Test
    void aGrantThatEndedBeforePrepaidNeitherBlocksNorCounts() {
        AiBudgetService ended = service(BudgetFixture.config("cycle.expires-at", "2026-12-29T00:00:00Z"));
        clock.set(Instant.parse("2026-12-20T00:00:00Z"));
        reserve(ended, "MEMBER", "DIET");
        clock.set(Instant.parse("2026-12-30T00:00:00Z"));

        assertThat(prepaid().adminView().heldUsd()).isEqualTo("0.00");
        reserve(prepaid(), "MEMBER", "DIET");
    }

    @ParameterizedTest
    @ValueSource(strings = {"member_limit_micro = 19000000", "member_limit_micro = 40000000, trainer_limit_micro = 4080000",
        "expires_at = TIMESTAMP '2027-01-31 00:00:00'", "grant_micro = 100000000"})
    void aStoredRowWithOtherTermsKeepsPrepaidClosed(String change) {
        reserve(prepaid(), "MEMBER", "DIET");
        jdbc.update("UPDATE ai_budget_cycles SET " + change);

        assertBlocked(BudgetBlock.CYCLE_CONFLICT, () -> reserve(prepaid(), "MEMBER", "DIET"));
        assertThat(prepaid().adminView().state()).isEqualTo(State.OFF);
    }

    // ---------------------------------------------------------------- 외부 시험 몫

    @Test
    void startupReservesTheExternalTestOnTheStoredCycleOnly() throws Exception {
        reserve(prepaid(), "MEMBER", "DIET");
        Map<String, Object> terms = termsWithoutExternal();
        List<Map<String, Object>> holds = jdbc.queryForList("SELECT * FROM ai_budget_reservations");

        AiBudgetService service = started(TEST_AMOUNT, "5.00");

        assertThat(externalMicro()).isEqualTo(5_000_000);
        assertThat(termsWithoutExternal()).isEqualTo(terms);
        assertThat(jdbc.queryForList("SELECT * FROM ai_budget_reservations")).isEqualTo(holds);
        admin(service).perform(get("/api/admin/ai-budget")).andExpect(status().isOk())
            .andExpect(jsonPath("$.externalTestReservationUsd").value("5.00"))
            .andExpect(jsonPath("$.externalUsd").value("5.00"))
            .andExpect(jsonPath("$.grantUsd").value("44.08"))
            .andExpect(jsonPath("$.committedUsd").value("0.00"))
            .andExpect(jsonPath("$.heldUsd").value("1.00"))
            .andExpect(jsonPath("$.remainingUsd").value("38.08"))
            .andExpect(jsonPath("$.pools[0].remainingUsd").value("38.08"))
            .andExpect(jsonPath("$.pools[1].remainingUsd").value("38.08"))
            .andExpect(jsonPath("$.state").value("OK"));

        for (int i = 0; i < 38; i++) {
            reserve(service, i % 2 == 0 ? "MEMBER" : "TRAINER", "DIET");
        }
        for (String pool : List.of("MEMBER", "TRAINER")) {
            assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(service, pool, "DIET"));
        }
    }

    /** 속성이 없으면 기동할 때 원장을 건드리지 않고 응답에도 필드가 없다. */
    @Test
    void withoutThePropertyNothingChanges() throws Exception {
        AiBudgetService service = started();
        assertThat(rows("ai_budget_cycles")).isZero();
        reserve(service, "MEMBER", "DIET");
        started();

        assertThat(externalMicro()).isZero();
        admin(service).perform(get("/api/admin/ai-budget"))
            .andExpect(jsonPath("$.remainingUsd").value("43.08"))
            .andExpect(jsonPath("$.externalTestReservationUsd").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.length()").value(15));
    }

    /**
     * HELD·UNKNOWN 은 예약액 전체, SETTLED 는 정산액을 두 풀 모두에서 빼고 UNUSED 는 빼지 않는다. 여기서는 4.0325 가 묶여
     * 9.0325 가 필요하다.
     */
    @ParameterizedTest
    @CsvSource({"9.04, true", "9.03, false"})
    void theReservationMustFitWhatEveryPoolLeaves(String amount, boolean fits) {
        AiBudgetService before = prepaid(AMOUNT, amount);
        BudgetHold held = null;
        for (String pool : List.of("MEMBER", "TRAINER")) {
            before.settle(reserve(before, pool, "DIET").reservationId(), "UNUSED", null, null);
            before.settle(reserve(before, pool, "DIET").reservationId(), "UNKNOWN", null, null);
            held = reserve(before, pool, "DIET");
        }
        before.settle(reserve(before, "TRAINER", "DIET").reservationId(), "SETTLED", 100, 10); // 0.0325
        List<Map<String, Object>> reservations = jdbc.queryForList("SELECT * FROM ai_budget_reservations");

        AiBudgetService service = started(AMOUNT, amount, TEST_AMOUNT, "5.00");

        assertThat(jdbc.queryForList("SELECT * FROM ai_budget_reservations")).isEqualTo(reservations);
        assertThat(externalMicro()).isEqualTo(fits ? 5_000_000 : 0);
        AdminAiBudget view = service.adminView();
        if (fits) {
            assertThat(view.remainingUsd()).isEqualTo("0.0075");
            assertThat(view.externalTestReservationUsd()).isEqualTo("5.00");
            return;
        }
        assertClosedWithoutReservation(service, BudgetBlock.CYCLE_CONFLICT);
        // 닫혀 있어도 정산은 되고, 자리가 생긴 뒤 다시 기동해야 적힌다.
        service.settle(held.reservationId(), "UNUSED", null, null);
        assertClosedWithoutReservation(service, BudgetBlock.CYCLE_CONFLICT);
        assertThat(started(AMOUNT, amount, TEST_AMOUNT, "5.00").adminView().externalTestReservationUsd())
            .isEqualTo("5.00");
    }

    @Test
    void aReservationLargerThanTheApprovedAmountIsRefused() {
        reserve(prepaid(AMOUNT, "3"), "MEMBER", "DIET");

        assertClosedWithoutReservation(started(AMOUNT, "3", TEST_AMOUNT, "5.00"), BudgetBlock.CYCLE_CONFLICT);
    }

    /** 이미 적힌 뒤에는 남은 금액을 다 써도 재시작이 충돌로 보이지 않고, 낮추거나 지워도 적힌 금액은 그대로다. */
    @Test
    void restartsNeitherRepeatNorReduceTheReservation() {
        reserve(prepaid(), "MEMBER", "DIET");
        AiBudgetService first = started(TEST_AMOUNT, "5.00");
        for (int i = 0; i < 38; i++) {
            reserve(first, "MEMBER", "DIET");
        }

        for (AiBudgetService restarted : List.of(started(TEST_AMOUNT, "5.00"), started(TEST_AMOUNT, "5"),
            started(TEST_AMOUNT, "0.01"), started())) {
            AdminAiBudget view = restarted.adminView();
            assertThat(externalMicro()).isEqualTo(5_000_000);
            assertThat(view.externalTestReservationUsd()).isEqualTo("5.00");
            assertThat(view.remainingUsd()).isEqualTo("0.08");
            assertThat(view.blockReason()).isEqualTo(BudgetBlock.CYCLE_STOP);
            assertBlocked(BudgetBlock.CYCLE_STOP, () -> reserve(restarted, "MEMBER", "DIET"));
        }
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
    }

    /** 늘릴 때는 늘어나는 만큼만 남은 금액과 비교한다. */
    @Test
    void raisingTheReservationNeedsRoomForTheDifferenceOnly() {
        reserve(prepaid(AMOUNT, "6"), "MEMBER", "DIET");
        started(AMOUNT, "6", TEST_AMOUNT, "4.00");
        assertThat(externalMicro()).isEqualTo(4_000_000);

        started(AMOUNT, "6", TEST_AMOUNT, "5.00");
        assertThat(externalMicro()).isEqualTo(5_000_000);
    }

    /** 등록된 주기가 없으면 새로 만들지 않는다. 외부 시험 몫이 원장에 없는 채로 예약을 받지도 않는다. */
    @Test
    void aMissingCycleIsNeverCreatedForTheReservation() {
        AiBudgetService service = started(TEST_AMOUNT, "5.00");

        assertBlocked(BudgetBlock.CYCLE_CONFLICT, () -> reserve(service, "MEMBER", "DIET"));
        assertThat(service.adminView().state()).isEqualTo(State.OFF);
        assertThat(service.adminView().externalTestReservationUsd()).isNull();
        assertThat(rows("ai_budget_cycles")).isZero();
    }

    @Test
    void reservationsStayClosedUntilTheStartupStepHasRun() {
        reserve(prepaid(), "MEMBER", "DIET");
        AiBudgetService service = prepaid(TEST_AMOUNT, "5.00");
        assertClosedWithoutReservation(service, BudgetBlock.CYCLE_CONFLICT);

        service.reserveExternalTest();
        reserve(service, "MEMBER", "DIET");
    }

    @ParameterizedTest
    @CsvSource({"enabled, false, DISABLED", "evidence.prepaid-approved, false, UNVERIFIED",
        "evidence.usage, '', UNVERIFIED", "prepaid.available-usd, 44.09, CONFIG_INVALID",
        "prepaid.available-usd, 23, CYCLE_CONFLICT", "prepaid.external-test-reservation-usd, 5.01, CONFIG_INVALID"})
    void aClosedOrMismatchedSettingWritesNothing(String key, String value, BudgetBlock reason) {
        reserve(prepaid(), "MEMBER", "DIET");

        Map<String, String> settings = BudgetFixture.prepaidSettings(TEST_AMOUNT, "5.00", key, value);
        AiBudgetService service = service(AiBudgetConfig.read(name ->
            settings.get(name.substring(AiBudgetConfig.PREFIX.length()))));
        service.reserveExternalTest();

        assertClosedWithoutReservation(service, reason);
    }

    @Test
    void nothingIsReservedOutsideTheApprovedPeriod() {
        reserve(prepaid(), "MEMBER", "DIET");

        clock.set(Instant.parse("2026-12-28T23:59:59Z"));
        assertClosedWithoutReservation(started(TEST_AMOUNT, "5.00"), BudgetBlock.CYCLE_NOT_STARTED);
        clock.set(DEADLINE);
        assertClosedWithoutReservation(started(TEST_AMOUNT, "5.00"), BudgetBlock.CYCLE_EXPIRED);
    }

    @Test
    void anOverlappingCycleNextToTheMatchingOneBlocksTheReservation() {
        reserve(prepaid(), "MEMBER", "DIET");
        jdbc.update("INSERT INTO ai_budget_cycles SELECT 'synthetic-overlap', starts_at, expires_at, grant_micro,"
            + " external_micro, qa_held_micro, reserve_micro, member_limit_micro, trainer_limit_micro, created_at"
            + " FROM ai_budget_cycles");

        assertClosedWithoutReservation(started(TEST_AMOUNT, "5.00"), BudgetBlock.CYCLE_CONFLICT);
        assertThat(jdbc.queryForObject("SELECT MAX(external_micro) FROM ai_budget_cycles", Long.class)).isZero();
    }

    /** 저장 중에 실패하면 되돌려지고, 기동은 계속되며, 예약은 막힌다. */
    @Test
    void aFailedStartupRollsBackAndKeepsReservationsClosed() {
        reserve(prepaid(), "MEMBER", "DIET");
        AiBudgetStore failing = new AiBudgetStore(jdbc) {
            @Override
            void raiseExternal(BudgetCycle cycle) {
                super.raiseExternal(cycle);
                throw new DataAccessResourceFailureException("synthetic");
            }
        };
        AiBudgetService service = new AiBudgetService(BudgetFixture.prepaid(TEST_AMOUNT, "5.00"), failing,
            mock(TrainerCreditLedger.class), new DataSourceTransactionManager(dataSource), clock);
        service.reserveExternalTest();
        assertClosedWithoutReservation(service, BudgetBlock.CYCLE_CONFLICT);

        jdbc.update("DELETE FROM ai_budget_lock");
        AiBudgetService unlocked = started(TEST_AMOUNT, "5.00");
        assertThat(externalMicro()).isZero();
        assertBlocked(BudgetBlock.LEDGER_UNAVAILABLE, () -> reserve(unlocked, "MEMBER", "DIET"));
    }

    /** 잠금을 기다리는 사이 다른 서버가 남은 자리를 쓰면, 기다리기 전의 합계로 통과하지 않는다. */
    @Test
    void startupReadsTheLedgerAfterWaitingForTheLock() throws Exception {
        reserve(prepaid(AMOUNT, "6"), "MEMBER", "DIET"); // 정확히 5.00 이 남는다
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection blocker = dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE").next();
            Future<AiBudgetService> waiting =
                executor.submit(() -> started(AMOUNT, "6", TEST_AMOUNT, "5.00"));
            Thread.sleep(300);
            assertThat(waiting.isDone()).isFalse();

            statement.executeUpdate("INSERT INTO ai_budget_reservations (reservation_id, request_id, cycle_id, pool,"
                + " feature, model, max_input, max_output, input_price_micro, output_price_micro, reserved_micro,"
                + " status, created_at) SELECT '" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "', cycle_id,"
                + " 'TRAINER', feature, model, max_input, max_output, input_price_micro, output_price_micro, 10000,"
                + " 'HELD', created_at FROM ai_budget_reservations");
            blocker.commit();

            assertClosedWithoutReservation(waiting.get(20, TimeUnit.SECONDS), BudgetBlock.CYCLE_CONFLICT);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 새 서버 두 대가 기동하는 동안 옛 설정의 서버가 예약을 채워도 합계는 승인 금액을 넘지 않고 몫은 한 번만 적힌다. */
    @Test
    void concurrentStartupsAndReservationsStayInsideTheApprovedAmount() throws Exception {
        reserve(prepaid(AMOUNT, "20"), "MEMBER", "DIET");
        int threads = 32;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                boolean starts = i % 16 == 7;
                String pool = i % 3 == 0 ? "TRAINER" : "MEMBER";
                futures.add(executor.submit(() -> {
                    start.await();
                    return starts ? started(AMOUNT, "20", TEST_AMOUNT, "5.00")
                        : attempt(prepaid(AMOUNT, "20"), pool, "WORKOUT");
                }));
            }
            start.countDown();
            for (Future<Object> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        // 예약이 15건을 넘긴 뒤에 기동했으면 적지 못한다. 어느 순서든 합계는 정확히 승인 금액에서 멈춘다.
        assertThat(externalMicro()).isIn(0L, 5_000_000L);
        assertThat(externalMicro() + heldMicro()).isEqualTo(20_000_000);
        assertThat(rows("ai_budget_cycles")).isEqualTo(1);
    }

    @Test
    void theContainerRunsTheStartupStep() {
        reserve(prepaid(), "MEMBER", "DIET");

        new ApplicationContextRunner()
            .withBean(AiBudgetService.class, () -> prepaid(TEST_AMOUNT, "5.00"))
            .run(context -> assertThat(context).hasNotFailed());

        assertThat(externalMicro()).isEqualTo(5_000_000);
    }

    // ---------------------------------------------------------------- 취소와 불확실한 결과

    @Test
    void onlyACancellationWithoutADispatchClaimReleasesTheHold() {
        AiBudgetService service = prepaid();
        BudgetHold cancelled = reserve(service, "MEMBER", "DIET");
        BudgetHold dispatched = reserve(service, "MEMBER", "DIET");
        jdbc.update("INSERT INTO ai_dispatch_claims (reservation_id) VALUES (?)", dispatched.reservationId());

        service.settle(cancelled.reservationId(), "UNUSED", null, null);
        service.settle(dispatched.reservationId(), "UNUSED", null, null);

        assertThat(statusOf(cancelled)).isEqualTo("UNUSED");
        assertThat(statusOf(dispatched)).isEqualTo("UNKNOWN");
        assertThat(service.adminView().heldUsd()).isEqualTo("1.00");
    }

    @Test
    void settlementStillWorksAfterTheDeadline() {
        BudgetHold hold = reserve(prepaid(), "MEMBER", "DIET");
        clock.set(DEADLINE.plusSeconds(60));

        prepaid().settle(hold.reservationId(), "SETTLED", 100, 10);

        assertThat(prepaid().adminView().committedUsd()).isEqualTo("0.0325");
        assertThat(prepaid().adminView().heldUsd()).isEqualTo("0.00");
    }

    // ---------------------------------------------------------------- 실제 전송 직전 경로

    @ParameterizedTest
    @CsvSource({"/generate-routine, ROUTINE", "/parse-log, WORKOUT", "/parse-diet, DIET", "/supplement-chat, SUPPLEMENT"})
    void everyPaidRouteReservesFromPrepaidBeforeSending(String route, String feature) throws Exception {
        MockClientHttpRequest request = post(route);
        ClientHttpRequestExecution transport = (sent, body) -> {
            String id = sent.getHeaders().getFirst("X-Fitcore-Reservation-Id");
            assertThat(jdbc.queryForMap("SELECT cycle_id, pool, feature, status FROM ai_budget_reservations"
                + " WHERE reservation_id = ?", id).values()).containsExactly(CYCLE_ID, "MEMBER", feature, "HELD");
            var response = new MockClientHttpResponse(new byte[0], HttpStatus.OK);
            response.getHeaders().set("X-Fitcore-Reservation-Id", id);
            response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
            response.getHeaders().set("X-Fitcore-Input-Tokens", "100");
            response.getHeaders().set("X-Fitcore-Output-Tokens", "10");
            return response;
        };

        interceptor(prepaid()).intercept(request, new byte[0], transport);

        assertThat(prepaid().adminView().committedUsd()).isEqualTo("0.0325");
        assertThat(prepaid().adminView().heldUsd()).isEqualTo("0.00");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/generate-routine", "/parse-log", "/parse-diet", "/supplement-chat"})
    void noPaidRouteIsSentWhenPrepaidIsClosedExpiredOrFull(String route) {
        List<String> sent = new ArrayList<>();
        ClientHttpRequestExecution transport = (request, body) -> {
            sent.add(route);
            return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
        };

        for (AiBudgetService closed : List.of(prepaid("enabled", "false"), prepaid("mode", "OTHER"),
            prepaid("evidence.prepaid-approved", ""), prepaid("features.diet.input-usd-per-million", "0"),
            prepaid(AMOUNT, null), prepaid(AMOUNT, "44.09"), prepaid(AMOUNT, "55.10"))) {
            assertRefused(closed, route, transport);
        }
        for (int i = 0; i < 44; i++) {
            reserve(prepaid(), "MEMBER", "WORKOUT");
        }
        assertRefused(prepaid(), route, transport);
        clock.set(DEADLINE);
        assertRefused(prepaid(), route, transport);

        assertThat(sent).isEmpty();
        assertThat(rows("ai_budget_reservations")).isEqualTo(44);
    }

    /** 선불 잔액이 남아 있어도 승인과 하루 횟수 확인이 먼저다. 거기서 거절되면 금액을 예약하지도 보내지도 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"/generate-routine", "/parse-log", "/parse-diet", "/supplement-chat"})
    void theDailyLimitGateStillComesBeforeThePrepaidBalance(String route) {
        PaidAiException refused = mock(PaidAiException.class);
        PaidAiGate gate = mock(PaidAiGate.class);
        when(gate.reserveCall(any())).thenThrow(refused);
        List<String> sent = new ArrayList<>();

        assertThatThrownBy(() -> interceptor(gate, prepaid()).intercept(post(route), new byte[0], (request, body) -> {
            sent.add(route);
            return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
        })).isSameAs(refused);

        assertThat(sent).isEmpty();
        assertThat(rows("ai_budget_reservations")).isZero();
    }

    @Test
    void aTimeoutKeepsTheWholeHoldAndLocalSpeechCostsNothing() throws Exception {
        assertThatThrownBy(() -> interceptor(prepaid()).intercept(post("/parse-diet"), new byte[0], (request, body) -> {
            throw new SocketTimeoutException("synthetic");
        })).isInstanceOf(SocketTimeoutException.class);
        assertThat(jdbc.queryForList("SELECT status FROM ai_budget_reservations", String.class))
            .containsExactly("UNKNOWN");
        assertThat(prepaid().adminView().heldUsd()).isEqualTo("1.00");

        interceptor(prepaid()).intercept(post("/stt"), new byte[0],
            (request, body) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));
        assertThat(rows("ai_budget_reservations")).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 관리자 응답

    @Test
    void adminResponseNamesPrepaidAndTheGrantResponseIsUnchanged() throws Exception {
        reserve(prepaid(), "MEMBER", "DIET");
        admin(prepaid()).perform(get("/api/admin/ai-budget")).andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value("PREPAID"))
            .andExpect(jsonPath("$.cycleId").value(CYCLE_ID))
            .andExpect(jsonPath("$.expiresAt").value("2027-01-12T15:00:00Z"))
            .andExpect(jsonPath("$.grantUsd").value("44.08"))
            .andExpect(jsonPath("$.externalUsd").value("0.00"))
            .andExpect(jsonPath("$.qaHeldUsd").value("0.00"))
            .andExpect(jsonPath("$.reserveUsd").value("0.00"))
            .andExpect(jsonPath("$.heldUsd").value("1.00"))
            .andExpect(jsonPath("$.remainingUsd").value("43.08"))
            .andExpect(jsonPath("$.state").value("OK"))
            .andExpect(jsonPath("$.pools.length()").value(2))
            // 두 줄 모두 같은 공용 금액이다. 한쪽을 0 으로 내보내면 화면이 전체 차단으로 읽는다.
            .andExpect(jsonPath("$.pools[0].limitUsd").value("44.08"))
            .andExpect(jsonPath("$.pools[0].heldUsd").value("1.00"))
            .andExpect(jsonPath("$.pools[0].remainingUsd").value("43.08"))
            .andExpect(jsonPath("$.pools[1].limitUsd").value("44.08"))
            .andExpect(jsonPath("$.pools[1].heldUsd").value("0.00"))
            .andExpect(jsonPath("$.pools[1].remainingUsd").value("43.08"));

        // 확인이 빠져 닫힌 선불도 무료 지급으로 보이지 않는다.
        admin(prepaid("evidence.usage", "")).perform(get("/api/admin/ai-budget"))
            .andExpect(jsonPath("$.mode").value("PREPAID"))
            .andExpect(jsonPath("$.blockReason").value("UNVERIFIED"));

        for (AiBudgetConfig grant : List.of(BudgetFixture.config(), BudgetFixture.config("evidence.cycle", ""))) {
            admin(service(grant)).perform(get("/api/admin/ai-budget")).andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.length()").value(14));
        }
    }

    /** 화면의 상태는 비율이 아니라 실제로 예약이 되는지를 따른다. 95% 를 지나도 들어갈 수 있으면 막혔다고 하지 않는다. */
    @Test
    void adminStateMatchesWhatCanActuallyBeReserved() {
        AiBudgetService service = prepaid();
        int reserved = 0;
        for (int target : new int[] {30, 31, 43}) { // 68.05%, 70.32%, 97.54%
            for (; reserved < target; reserved++) {
                reserve(service, "MEMBER", "DIET");
            }
            assertThat(service.adminView().state()).as("%d", target).isEqualTo(target < 31 ? State.OK : State.WARN);
            assertThat(service.adminView().blockReason()).isNull();
        }
        assertThat(service.adminView().remainingUsd()).isEqualTo("1.08");

        reserve(service, "MEMBER", "DIET");
        assertThat(service.adminView().state()).isEqualTo(State.STOP);
        assertThat(service.adminView().blockReason()).isEqualTo(BudgetBlock.CYCLE_STOP);
        assertThat(service.adminView().remainingUsd()).isEqualTo("0.08");
    }

    // ---------------------------------------------------------------- helpers

    private AiBudgetService prepaid(String... overrides) {
        return service(BudgetFixture.prepaid(overrides));
    }

    /** 컨테이너가 기동할 때처럼 외부 시험 몫까지 처리한 서버 */
    private AiBudgetService started(String... overrides) {
        AiBudgetService service = prepaid(overrides);
        service.reserveExternalTest();
        return service;
    }

    private AiBudgetService service(AiBudgetConfig config) {
        return new AiBudgetService(config, new AiBudgetStore(jdbc), mock(TrainerCreditLedger.class),
            new DataSourceTransactionManager(dataSource), clock);
    }

    private static BudgetHold reserve(AiBudgetService service, String pool, String feature) {
        return service.reserve(UUID.randomUUID().toString(), pool, feature);
    }

    private static Object attempt(AiBudgetService service, String pool, String feature) {
        try {
            return reserve(service, pool, feature);
        } catch (AiBudgetException e) {
            return e.getReason();
        }
    }

    private static PaidAiInterceptor interceptor(AiBudgetService service) {
        PaidAiGate gate = mock(PaidAiGate.class);
        when(gate.reserveCall(any())).thenReturn("synthetic-internal-token-0123456789");
        AdmissionFixture.admitWithoutCredits(gate);
        return interceptor(gate, service);
    }

    private static PaidAiInterceptor interceptor(PaidAiGate gate, AiBudgetService service) {
        return new PaidAiInterceptor(gate,
            new StaticListableBeanFactory(Map.of("budget", service)).getBeanProvider(AiBudgetService.class));
    }

    private static MockClientHttpRequest post(String route) {
        return new MockClientHttpRequest(HttpMethod.POST, URI.create("http://offline.invalid/api/ai" + route));
    }

    private static void assertRefused(AiBudgetService service, String route, ClientHttpRequestExecution transport) {
        assertThatThrownBy(() -> interceptor(service).intercept(post(route), new byte[0], transport))
            .isInstanceOf(PaidAiException.class);
    }

    private static MockMvc admin(AiBudgetService service) {
        return MockMvcBuilders.standaloneSetup(
            new AiBudgetAdminController(mock(SecurityUtils.class), mock(TrainerAccess.class), service)).build();
    }

    private static void assertBlocked(BudgetBlock reason, ThrowingCallable call) {
        AiBudgetException thrown = catchThrowableOfType(AiBudgetException.class, call);
        assertThat(thrown).isNotNull();
        assertThat(thrown.getReason()).isEqualTo(reason);
    }

    /** 원장의 external 은 0 그대로이고, 예약과 화면은 같은 이유로 닫혀 있다. */
    private void assertClosedWithoutReservation(AiBudgetService service, BudgetBlock reason) {
        int before = rows("ai_budget_reservations");
        assertBlocked(reason, () -> reserve(service, "MEMBER", "DIET"));
        assertThat(rows("ai_budget_reservations")).isEqualTo(before);
        assertThat(externalMicro()).isZero();
        AdminAiBudget view = service.adminView();
        assertThat(view.state()).isEqualTo(State.OFF);
        assertThat(view.blockReason()).isEqualTo(reason);
        assertThat(view.remainingUsd()).isEqualTo("0.00");
        assertThat(view.externalTestReservationUsd()).isNull();
    }

    private long externalMicro() {
        Long external = jdbc.queryForObject("SELECT external_micro FROM ai_budget_cycles WHERE cycle_id = ?",
            Long.class, CYCLE_ID);
        return external == null ? 0 : external;
    }

    private Map<String, Object> termsWithoutExternal() {
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM ai_budget_cycles");
        row.remove("external_micro");
        return row;
    }

    private String statusOf(BudgetHold hold) {
        return jdbc.queryForObject("SELECT status FROM ai_budget_reservations WHERE reservation_id = ?", String.class,
            hold.reservationId());
    }

    private long heldMicro() {
        return heldMicro("MEMBER") + heldMicro("TRAINER");
    }

    private long heldMicro(String pool) {
        Long sum = jdbc.queryForObject("SELECT COALESCE(SUM(reserved_micro), 0) FROM ai_budget_reservations"
            + " WHERE status = 'HELD' AND pool = ?", Long.class, pool);
        return sum == null ? 0 : sum;
    }

    private int rows(String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }
}
