package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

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
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.credit.CreditFixture.Balance;
import com.fitcore.api.domain.trainer.credit.CreditTariff;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;

/** V22, V23, V50 스크립트를 빈 H2 에 적용하고, 금액과 크레딧이 늘 함께 움직이는지 실제 커밋과 잠금으로 확인한다. */
class AiBudgetCreditTest {
    private final String trainer = UUID.randomUUID().toString();
    private final String otherTrainer = UUID.randomUUID().toString();
    private final SettableClock clock = new SettableClock(BudgetFixture.START.plus(Duration.ofDays(3)));
    private DriverManagerDataSource dataSource;
    private Connection schemaConnection;
    private JdbcTemplate jdbc;

    @BeforeEach
    void createLedger() throws SQLException {
        dataSource = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        ResourceDatabasePopulator schema = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V22__ai_budget.sql"),
            new ClassPathResource("db/migration/V23__ai_dispatch_claims.sql"),
            new ClassPathResource("db/migration/V50__trainer_credits.sql"));
        schema.setSqlScriptEncoding("UTF-8");
        // AiBudgetLedgerTest 와 같은 이유로 DDL 세션을 끝까지 열어 둔다.
        schemaConnection = dataSource.getConnection();
        try (var statement = schemaConnection.createStatement()) {
            // V50 이 가리키는 열만 있는 계정 표
            statement.execute("CREATE TABLE user_profiles (user_id CHAR(36) NOT NULL PRIMARY KEY)");
        }
        schema.populate(schemaConnection);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO user_profiles (user_id) VALUES (?), (?)", trainer, otherTrainer);
    }

    @AfterEach
    void dropLedger() throws SQLException {
        try (var connection = schemaConnection; var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    // ---------------------------------------------------------------- 묶고 닫기

    @ParameterizedTest
    @CsvSource({"WORKOUT, 1", "SUPPLEMENT, 2", "DIET, 20", "ROUTINE, 30"})
    void aCallHoldsItsFixedPriceAndTheReceiptDecidesWhereItGoes(String feature, int price) {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 100);

        BudgetHold settled = reserve(service, feature);
        assertBalance(100 - price, price, 0);
        service.settle(settled.reservationId(), "SETTLED", 100, 10);
        assertBalance(100 - price, 0, price);

        BudgetHold unused = reserve(service, feature);
        service.settle(unused.reservationId(), "UNUSED", null, null);
        assertBalance(100 - price, 0, price);

        // 모델을 불렀는지 모르면 금액처럼 쓴 것으로 본다.
        BudgetHold unknown = reserve(service, feature);
        service.settle(unknown.reservationId(), "UNKNOWN", null, null);
        assertBalance(100 - 2 * price, 0, 2 * price);

        assertThat(List.of(charge(settled), charge(unused), charge(unknown)))
            .containsExactly("SPENT", "RETURNED", "SPENT");
        assertThat(jdbc.queryForList("SELECT DISTINCT amount FROM trainer_credit_charges", Integer.class))
            .containsExactly(price);
    }

    @Test
    void aFeatureWithoutAPriceIsAnErrorAndNotFree() {
        assertThatThrownBy(() -> CreditTariff.price("IMAGE")).isInstanceOf(IllegalArgumentException.class);
    }

    /** 어떤 순서로 몇 번을 닫아도 한 번만 움직인다. */
    @Test
    void repeatedAndConflictingReceiptsMoveTheCreditsOnce() {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 100);
        BudgetHold used = reserve(service, "DIET");
        for (int output : List.of(10, 10, 11)) {
            service.settle(used.reservationId(), "SETTLED", 100, output);
            assertBalance(80, 0, 20);
        }
        service.settle(used.reservationId(), "UNUSED", null, null);
        assertBalance(80, 0, 20);

        BudgetHold unused = reserve(service, "DIET");
        for (int i = 0; i < 2; i++) {
            service.settle(unused.reservationId(), "UNUSED", null, null);
            assertBalance(80, 0, 20);
        }
        // 쓰지 않았다던 호출의 사용량이 뒤늦게 오면 돌려준 크레딧을 다시 가져온다.
        for (int i = 0; i < 2; i++) {
            service.settle(unused.reservationId(), "SETTLED", 100, 10);
            assertBalance(60, 0, 40);
        }
    }

    @Test
    void returnedCreditsAlreadyGoneAreNotTakenBackBelowZero() {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 20);
        BudgetHold unused = reserve(service, "DIET");
        service.settle(unused.reservationId(), "UNUSED", null, null);
        CreditFixture.fund(jdbc, trainer, -20);

        service.settle(unused.reservationId(), "SETTLED", 100, 10);

        assertBalance(0, 0, 0);
        assertThat(charge(unused)).isEqualTo("RETURNED");
        assertThat(service.adminView().heldUsd()).as("금액은 그대로 묶인다").isEqualTo("1.00");
    }

    /** 이미 보내도 된다고 확인해 준 예약이면 쓰지 않았다는 답을 믿지 않는다. */
    @Test
    void anUnusedReceiptOfADispatchedCallReturnsNothing() {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 20);
        BudgetHold hold = reserve(service, "DIET");
        jdbc.update("INSERT INTO ai_dispatch_claims (reservation_id) VALUES (?)", hold.reservationId());

        service.settle(hold.reservationId(), "UNUSED", null, null);

        assertBalance(0, 0, 20);
    }

    @Test
    void aCallInProgressCanBeClosedAfterItsTrainerWasErased() {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 100);
        BudgetHold hold = reserve(service, "DIET");

        jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", trainer);
        service.settle(hold.reservationId(), "SETTLED", 100, 10);

        assertThat(rows("trainer_credit_accounts")).isZero();
        assertThat(charge(hold)).isEqualTo("SPENT");
        assertThat(jdbc.queryForObject("SELECT trainer_id FROM trainer_credit_charges", String.class)).isNull();
        assertThat(service.adminView().committedUsd()).isEqualTo("0.0325");
    }

    // ---------------------------------------------------------------- 함께 막힘

    @Test
    void tooFewCreditsHoldNeitherCreditsNorMoney() {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 19);

        assertBlocked(BudgetBlock.CREDIT_LIMIT, () -> reserve(service, "DIET"));
        // 지급받은 적이 없으면 0 이고, 다른 트레이너의 잔액은 쓰지 못한다.
        assertBlocked(BudgetBlock.CREDIT_LIMIT, () -> service.reserve(id(), "MEMBER", "WORKOUT", otherTrainer));

        assertBalance(19, 0, 0);
        assertThat(rows("trainer_credit_charges")).isZero();
        assertThat(rows("ai_budget_reservations")).isZero();
        reserve(service, "SUPPLEMENT");
        assertBalance(17, 2, 0);
    }

    @Test
    void aRefusalByTheMoneyLedgerLeavesTheCreditsAlone() {
        AiBudgetService service = service("cycle.member-limit-usd", "1");
        CreditFixture.fund(jdbc, trainer, 100);
        String requestId = id();
        BudgetHold hold = service.reserve(requestId, "MEMBER", "DIET", trainer);

        assertBlocked(BudgetBlock.DUPLICATE_REQUEST, () -> service.reserve(requestId, "MEMBER", "DIET", trainer));
        assertBlocked(BudgetBlock.POOL_LIMIT, () -> reserve(service, "WORKOUT"));
        assertBlocked(BudgetBlock.DISABLED, () -> reserve(service("enabled", "false"), "WORKOUT"));
        clock.set(BudgetFixture.EXPIRY);
        assertBlocked(BudgetBlock.CYCLE_EXPIRED, () -> reserve(service, "WORKOUT"));
        jdbc.update("DELETE FROM ai_budget_lock");
        assertBlocked(BudgetBlock.LEDGER_UNAVAILABLE, () -> reserve(service, "WORKOUT"));
        assertBlocked(BudgetBlock.LEDGER_UNAVAILABLE,
            () -> service.settle(hold.reservationId(), "UNUSED", null, null));

        assertBalance(80, 20, 0);
        assertThat(rows("trainer_credit_charges")).isOne();
    }

    /** 크레딧을 묶은 뒤에 금액 기록이 실패하면 크레딧도 되돌아간다. */
    @Test
    void aFailedMoneyRecordRollsTheCreditsBack() throws SQLException {
        AiBudgetService service = service();
        CreditFixture.fund(jdbc, trainer, 100);
        reserve(service, "DIET");
        try (var statement = schemaConnection.createStatement()) {
            statement.execute("ALTER TABLE ai_budget_reservations ADD CONSTRAINT synthetic_failure"
                + " CHECK (feature <> 'WORKOUT')");
        }

        assertBlocked(BudgetBlock.LEDGER_UNAVAILABLE, () -> reserve(service, "WORKOUT"));

        assertBalance(80, 20, 0);
        assertThat(rows("trainer_credit_charges")).isOne();
    }

    /** 크레딧을 쓰지 않는 호출은 그렇다고 밝혀야 한다. 낼 사람을 모르는 호출은 무료가 아니라 거절이다. */
    @Test
    void onlyTheCreditFreeCallSkipsTheCreditsAndItStillHoldsMoney() {
        AiBudgetService service = service("cycle.member-limit-usd", "1");
        for (String nobody : new String[] {null, "", " "}) {
            assertBlocked(BudgetBlock.INVALID_REQUEST, () -> service.reserve(id(), "MEMBER", "DIET", nobody));
        }

        BudgetHold free = service.reserve(id(), "MEMBER", "DIET");
        assertBlocked(BudgetBlock.POOL_LIMIT, () -> service.reserve(id(), "MEMBER", "DIET"));
        service.settle(free.reservationId(), "SETTLED", 100, 10);

        assertThat(rows("trainer_credit_charges")).isZero();
        assertThat(rows("trainer_credit_accounts")).isZero();
        assertThat(service.adminView().committedUsd()).isEqualTo("0.0325");
    }

    // ---------------------------------------------------------------- 동시성: 서버 두 대를 흉내 낸다

    @Test
    void twentyCreditsPayForExactlyOneOfTwentySimultaneousDietCalls() throws Exception {
        List<AiBudgetService> servers = List.of(service(), service());
        CreditFixture.fund(jdbc, trainer, 20);
        CreditFixture.fund(jdbc, otherTrainer, 20);

        List<Object> results = CreditFixture.together(20, i -> () -> attempt(servers.get(i % 2), id()));

        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(1);
        assertThat(results).filteredOn(BudgetBlock.CREDIT_LIMIT::equals).hasSize(19);
        assertBalance(0, 20, 0);
        assertThat(CreditFixture.balance(jdbc, otherTrainer)).isEqualTo(Balance.of(20));
        assertThat(rows("trainer_credit_charges")).isOne();
        assertThat(rows("ai_budget_reservations")).isOne();
    }

    @Test
    void simultaneousRetriesOfOneRequestAreChargedOnce() throws Exception {
        List<AiBudgetService> servers = List.of(service(), service());
        CreditFixture.fund(jdbc, trainer, 1000);
        String requestId = id();

        List<Object> results = CreditFixture.together(10, i -> () -> attempt(servers.get(i % 2), requestId));

        assertThat(results).filteredOn(BudgetHold.class::isInstance).hasSize(1);
        assertThat(results).filteredOn(BudgetBlock.DUPLICATE_REQUEST::equals).hasSize(9);
        assertBalance(980, 20, 0);
    }

    @Test
    void simultaneousReceiptsReturnTheCreditsOnce() throws Exception {
        List<AiBudgetService> servers = List.of(service(), service());
        CreditFixture.fund(jdbc, trainer, 100);
        BudgetHold hold = reserve(servers.getFirst(), "ROUTINE");

        CreditFixture.together(8, i -> () -> {
            servers.get(i % 2).settle(hold.reservationId(), "UNUSED", null, null);
            return null;
        });

        assertBalance(100, 0, 0);
    }

    // ---------------------------------------------------------------- helpers

    private AiBudgetService service(String... overrides) {
        return new AiBudgetService(BudgetFixture.config(overrides), new AiBudgetStore(jdbc),
            new TrainerCreditLedger(jdbc), new DataSourceTransactionManager(dataSource), clock);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private BudgetHold reserve(AiBudgetService service, String feature) {
        return service.reserve(id(), "MEMBER", feature, trainer);
    }

    /** 성공하면 BudgetHold, 막히면 BudgetBlock. */
    private Object attempt(AiBudgetService service, String requestId) {
        try {
            return service.reserve(requestId, "MEMBER", "DIET", trainer);
        } catch (AiBudgetException e) {
            return e.getReason();
        }
    }

    private void assertBalance(long available, long held, long spent) {
        assertThat(CreditFixture.balance(jdbc, trainer)).isEqualTo(new Balance(available, held, spent));
    }

    private String charge(BudgetHold hold) {
        return jdbc.queryForObject("SELECT status FROM trainer_credit_charges WHERE reservation_id = ?", String.class,
            hold.reservationId());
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
