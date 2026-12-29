package com.fitcore.api.domain.weight.gym;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariDataSource;

/** 이미 장비가 있는 DB 에 V34 를 적용한다. */
class WeightEquipmentUnitMigrationTest {
    /** H2 의 CHECK 는 그것을 만든 연결이 닫히면 쓸 수 없다. 앱처럼 풀을 쓴다. */
    private final HikariDataSource database = new HikariDataSource();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);

    @BeforeEach
    void open() {
        database.setJdbcUrl("jdbc:h2:mem:units-" + UUID.randomUUID() + ";MODE=MySQL");
        database.setUsername("sa");
        database.setPassword("");
    }

    @AfterEach
    void close() {
        database.close();
    }

    @Test
    void equipmentRegisteredEarlierKeepsItsValuesAndGetsNoUnit() {
        migrate("32");
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        jdbc.update("INSERT INTO weight_equipment (equipment_id, user_id, gym_name, machine_alias, exercise_id, unit_kg,"
            + " weights_kg, created_at, updated_at) VALUES ('old', 'u', 'g', 'a', '30', 2.5, '20,22.5', NOW(), NOW())");

        migrate("34");

        assertThat(jdbc.queryForMap("SELECT unit_kg, weights_kg, unit FROM weight_equipment WHERE equipment_id = 'old'"))
            .hasEntrySatisfying("unit_kg", value -> assertThat(value.toString()).isEqualTo("2.50"))
            .hasEntrySatisfying("weights_kg", value -> assertThat(value).asString().contains("20,22.5"))
            .containsEntry("unit", null);
        for (String unit : new String[] {"KG", "PER_HAND_KG", "ASSIST_KG"}) {
            assertThat(jdbc.update("UPDATE weight_equipment SET unit = ?", unit)).isOne();
        }
        assertThatThrownBy(() -> jdbc.update("UPDATE weight_equipment SET unit = 'LB'"))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(database).locations("classpath:db/migration").target(version).load().migrate();
    }
}
