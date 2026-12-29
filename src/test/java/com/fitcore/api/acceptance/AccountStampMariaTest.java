package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The same on a real MariaDB with Flyway's own schema.
 *
 * <p>Runs only when FC_STAMP_PASSWORD is set, and only against the dedicated local schema named below. Nothing is dropped:
 * every test brings new synthetic accounts, so it can run again on the same schema.
 */
@EnabledIf("databaseProvided")
// As in production: the entities must match what Flyway built.
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=validate")
class AccountStampMariaTest extends AccountStampSupport {
    private static final String SCHEMA = "isolated_stamp";
    private static final String PASSWORD = "FC_STAMP_PASSWORD";

    /** A plain condition: the environment-variable one puts the value in its reason text. */
    static boolean databaseProvided() {
        String password = System.getenv(PASSWORD);
        return password != null && !password.isEmpty();
    }

    @DynamicPropertySource
    static void mariaDb(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mariadb://127.0.0.1:33981/" + SCHEMA);
        registry.add("spring.datasource.username", () -> SCHEMA);
        registry.add("spring.datasource.password", () -> System.getenv(PASSWORD));
        registry.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.MariaDBDialect");
    }

    @BeforeEach
    void isTheDedicatedMariaDbSchema() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(SCHEMA);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).containsIgnoringCase("mariadb");
    }

    /** The inherited snapshot names tables the H2 way. */
    @Override
    Map<String, List<String>> rows(Collection<String> accounts, boolean naming) {
        Map<String, List<String>> rows = new TreeMap<>();
        for (String table : jdbc.query("SHOW FULL TABLES WHERE Table_type = 'BASE TABLE'",
            (rs, row) -> rs.getString(1))) {
            rows.put(table, jdbc.query("SELECT * FROM `" + table + "`", (rs, row) -> {
                List<String> values = new ArrayList<>();
                for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                    values.add(rs.getString(column));
                }
                return values.toString();
            }).stream().filter(row -> accounts.stream().anyMatch(row::contains) == naming).sorted().toList());
        }
        assertThat(rows.values()).as("The snapshot must see data").anyMatch(found -> !found.isEmpty());
        return rows;
    }
}
