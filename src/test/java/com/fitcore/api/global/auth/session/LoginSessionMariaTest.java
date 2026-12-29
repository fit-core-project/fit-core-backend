package com.fitcore.api.global.auth.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * 같은 확인을 실제 MariaDB 의 잠금과 Flyway 스키마에서 한다. FC_SESSION_PORT 와 FC_SESSION_PASSWORD 가 있을 때만,
 * 아래 이름의 전용 로컬 스키마에서만 실행한다. 매번 새 합성 계정을 만들고 아무것도 지우지 않는다.
 */
@EnabledIf("databaseProvided")
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=validate")
class LoginSessionMariaTest extends LoginSessionTest {
    private static final String SCHEMA = "isolated_session";

    static boolean databaseProvided() {
        return System.getenv("FC_SESSION_PORT") != null && System.getenv("FC_SESSION_PASSWORD") != null;
    }

    @DynamicPropertySource
    static void mariaDb(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
            () -> "jdbc:mariadb://127.0.0.1:" + System.getenv("FC_SESSION_PORT") + "/" + SCHEMA);
        registry.add("spring.datasource.username", () -> SCHEMA);
        registry.add("spring.datasource.password", () -> System.getenv("FC_SESSION_PASSWORD"));
        registry.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.MariaDBDialect");
    }

    @BeforeEach
    void isTheDedicatedMariaDbSchema() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(SCHEMA);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).containsIgnoringCase("mariadb");
    }
}
