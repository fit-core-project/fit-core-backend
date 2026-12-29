package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

/** 준비 확인은 실제 선불에만 붙는다. 무료 지급 방식의 설정이 선불로 읽히면 기존 경로가 막힌다. */
class PrepaidModeTest {

    @Test
    void onlyACompletePrepaidConfigurationIsOpen() {
        assertThat(read(BudgetFixture.prepaidSettings())).isEqualTo(PrepaidMode.OPEN);
    }

    @ParameterizedTest
    @CsvSource({
        "evidence.prepaid-approved, false", "evidence.autoreload-disabled, ''", "evidence.usage, TRUE",
        "evidence.prices, ${UNRESOLVED}", "prepaid.available-usd, ''", "prepaid.available-usd, 44.09",
        "features.diet.input-usd-per-million, 0"
    })
    void prepaidWithoutItsApprovalsIsClosedAndNotIgnored(String key, String value) {
        assertThat(read(BudgetFixture.prepaidSettings(key, value))).isEqualTo(PrepaidMode.CLOSED);
    }

    @ParameterizedTest
    @CsvSource({"enabled, false", "enabled, ''", "mode, prepaid", "mode, ''", "mode, GRANT", "mode, ${UNRESOLVED}"})
    void anythingElseIsNotPrepaid(String key, String value) {
        assertThat(read(BudgetFixture.prepaidSettings(key, value))).isEqualTo(PrepaidMode.OFF);
    }

    @Test
    void theGrantModeAndAnUnconfiguredServerAreOff() {
        assertThat(read(BudgetFixture.settings())).isEqualTo(PrepaidMode.OFF);
        assertThat(read(Map.of())).isEqualTo(PrepaidMode.OFF);
    }

    private static PrepaidMode read(Map<String, String> values) {
        MockEnvironment environment = new MockEnvironment();
        values.forEach((key, value) -> environment.setProperty(AiBudgetConfig.PREFIX + key, value));
        return PrepaidMode.read(environment);
    }
}
