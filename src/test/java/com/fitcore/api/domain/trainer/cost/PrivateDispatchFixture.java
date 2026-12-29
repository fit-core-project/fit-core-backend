package com.fitcore.api.domain.trainer.cost;

import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.fitcore.api.domain.trainer.cost.BudgetFixture.SettableClock;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;

/**
 * AI 서버(Python) 쪽과 나누는 합성 예시와, 그 예시의 예약 한 건이 들어 있는 빈 H2. 실제 키나 단가가 아니다.
 *
 * <p>예약액은 98304 * 2.5 + 4096 * 15 = 307,200 마이크로달러로 최대 비용과 정확히 같다.
 */
final class PrivateDispatchFixture implements AutoCloseable {
    static final String KEY = "x".repeat(32);
    static final String NONCE = "0123456789abcdef0123456789abcdef";
    static final String RESERVATION = "11111111-1111-4111-8111-111111111111";
    static final String CLAIM_BODY = "CLAIM|1800000000|0123456789abcdef0123456789abcdef"
        + "|11111111-1111-4111-8111-111111111111|DIET|gpt-5.4|98304|4096";
    static final String CLAIM_REQUEST_MAC = "54a7a04914f05d0eb1fc5bf8b2c106dc13b375af71f7384ad771c53c46a0d54d";
    static final String CLAIM_RESPONSE_MAC = "39a5c3af0abe9704b47b232de3af4b681d28a73eb85ec064a3bf7ee74e97ce3a";
    static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);

    private static final String REQUEST_PREFIX = "fitcore-dispatch-v1:";

    final SettableClock clock = new SettableClock(NOW);
    final DriverManagerDataSource dataSource = new DriverManagerDataSource(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
    final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    // H2 2.4 는 CHECK 를 만든 세션을 계속 쓰므로 AiBudgetLedgerTest 와 같이 열어 둔다.
    private final Connection schemaConnection;

    PrivateDispatchFixture() throws SQLException {
        ResourceDatabasePopulator schema = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V22__ai_budget.sql"),
            new ClassPathResource("db/migration/V23__ai_dispatch_claims.sql"));
        schema.setSqlScriptEncoding("UTF-8");
        schemaConnection = dataSource.getConnection();
        schema.populate(schemaConnection);
        LocalDateTime now = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
        jdbc.update("INSERT INTO ai_budget_cycles (cycle_id, starts_at, expires_at, grant_micro, external_micro,"
                + " qa_held_micro, reserve_micro, member_limit_micro, trainer_limit_micro, created_at)"
                + " VALUES ('synthetic', ?, ?, 100000000, 0, 20000000, 10000000, 60000000, 10000000, ?)",
            now.minusHours(1), now.plusHours(1), now.minusHours(1));
        hold(RESERVATION);
    }

    void hold(String reservationId) {
        jdbc.update("INSERT INTO ai_budget_reservations (reservation_id, request_id, cycle_id, pool, feature, model,"
                + " max_input, max_output, input_price_micro, output_price_micro, reserved_micro, status, created_at)"
                + " VALUES (?, ?, 'synthetic', 'MEMBER', 'DIET', 'gpt-5.4', 98304, 4096, 2500000, 15000000, 307200,"
                + " 'HELD', ?)",
            reservationId, UUID.randomUUID().toString(), LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
    }

    PrivateDispatchLedger ledger() {
        return ledger(clock);
    }

    PrivateDispatchLedger ledger(Clock ledgerClock) {
        return new PrivateDispatchLedger(new AiBudgetStore(jdbc), jdbc, new DataSourceTransactionManager(dataSource),
            ledgerClock);
    }

    PrivateDispatchVerifier verifier() {
        return new PrivateDispatchVerifier(new PrivateDispatchMac(KEY), ledger(), clock);
    }

    AiBudgetService settlement() {
        return new AiBudgetService(BudgetFixture.config(), new AiBudgetStore(jdbc), mock(TrainerCreditLedger.class),
            new DataSourceTransactionManager(dataSource), clock);
    }

    int claims() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM ai_dispatch_claims", Integer.class);
        return count == null ? -1 : count;
    }

    /** 상태와 차감액. 확인 창구는 이 값을 바꾸지 않아야 한다. */
    String money(String reservationId) {
        return jdbc.queryForObject("SELECT CONCAT(status, ':', reserved_micro, ':', charged_micro)"
            + " FROM ai_budget_reservations WHERE reservation_id = ?", String.class, reservationId);
    }

    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    static String nonce() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static String claim(String reservationId) {
        return claim(NOW, reservationId);
    }

    static String claim(Instant at, String reservationId) {
        return "CLAIM|" + at.getEpochSecond() + "|" + nonce() + "|" + reservationId + "|DIET|gpt-5.4|98304|4096";
    }

    static String unused(String reservationId) {
        return "UNUSED|" + NOW.getEpochSecond() + "|" + nonce() + "|" + reservationId;
    }

    static String sign(byte[] body) {
        return hmac(REQUEST_PREFIX, body);
    }

    /** 운영 코드를 쓰지 않고 RFC 2104 대로 직접 계산한다. 키가 블록(64바이트)보다 짧을 때만 맞다. */
    static String hmac(String prefix, byte[] body) {
        byte[] inner = new byte[64];
        byte[] outer = new byte[64];
        byte[] key = ascii(KEY);
        for (int i = 0; i < 64; i++) {
            byte value = i < key.length ? key[i] : 0;
            inner[i] = (byte) (value ^ 0x36);
            outer[i] = (byte) (value ^ 0x5c);
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(inner);
            sha.update(ascii(prefix));
            byte[] digest = sha.digest(body);
            sha.update(outer);
            return HexFormat.of().formatHex(sha.digest(digest));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 스키마를 만든 세션에서 실행한다. 다른 세션에서 바꾸면 그 세션이 닫힌 뒤 CHECK 를 계산하지 못한다. */
    void alter(String sql) throws SQLException {
        try (var statement = schemaConnection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    public void close() throws SQLException {
        try (var connection = schemaConnection; var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }
}
