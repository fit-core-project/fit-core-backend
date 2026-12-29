package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** 선불 방식은 정확한 mode, 네 가지 확인, 0.01 ~ 44.08 의 금액이 모두 있어야 열리고, 이름과 기간은 설정으로 바꿀 수 없다. */
class AiBudgetPrepaidConfigTest {

    @Test
    void prepaidOpensWithoutAnyGrantSettingAndUsesTheFixedAuthorization() {
        assertThat(BudgetFixture.prepaidSettings().keySet())
            .noneMatch(key -> key.startsWith("cycle.") || key.equals("evidence.cycle")
                || key.equals("evidence.paid-disabled"));

        AiBudgetConfig config = BudgetFixture.prepaid();

        assertThat(config.enabled()).isTrue();
        assertThat(config.prepaid()).isTrue();
        assertThat(config.problem()).isNull();
        assertThat(config.plans()).hasSize(4);
        BudgetCycle cycle = config.cycle();
        assertThat(cycle.id()).isEqualTo("fitcore-prepaid-20261229");
        assertThat(cycle.startsAt()).isEqualTo(Instant.parse("2026-12-29T00:00:00Z"));
        assertThat(cycle.expiresAt()).isEqualTo(Instant.parse("2027-01-12T15:00:00Z"));
        assertThat(cycle.grant()).isEqualTo(44_080_000);
        assertThat(cycle.external() + cycle.qaHeld() + cycle.reserve()).isZero();
        // V22 의 CHECK 안에서 전액을 한 칸에 적는다. 트레이너 몫으로 떼어 둔 금액이 없다.
        assertThat(cycle.memberLimit()).isEqualTo(44_080_000);
        assertThat(cycle.trainerLimit()).isZero();
    }

    @ParameterizedTest
    @CsvSource({"0.01, 10000", "0.1, 100000", "1, 1000000", "23, 23000000", "44, 44000000", "44.0, 44000000",
        "44.07, 44070000", "44.08, 44080000"})
    void everyAmountUpToTheCeilingIsTakenExactly(String amount, long micro) {
        AiBudgetConfig config = BudgetFixture.prepaid("prepaid.available-usd", amount);

        assertThat(config.problem()).isNull();
        assertThat(config.cycle()).isEqualTo(BudgetCycle.prepaid(micro));
        assertThat(config.cycle().grant()).isEqualTo(micro);
    }

    /** 금액은 기본값이 없다. 빠졌거나 범위를 벗어나거나 읽기 애매하면 줄여서 쓰지 않고 닫는다. 줄이기 전 잔액 55.10 도 마찬가지다. */
    @Test
    void missingInvalidOrLargerAmountCloses() {
        for (String amount : new String[] {null, "", " ", "0", "0.00", "0.001", "0.009", "-1", "-0.01", "+5", "44.09",
            "44.081", "44.080", "44.1", "45", "55.1", "55.10", "55.11", "100", "440.8", "4408", "1000", " 44.08",
            "44.08 ", "44,08", "$44.08", "4e1", "5.", ".5", "0x10", "NaN", "Infinity", "true", "\uFF14\uFF14",
            "${FIT_TRAINER_COST_PREPAID_AVAILABLE_USD}"}) {
            AiBudgetConfig config = BudgetFixture.prepaid("prepaid.available-usd", amount);

            assertThat(config.problem()).as("%s", amount).isEqualTo(BudgetBlock.CONFIG_INVALID);
            assertThat(config.cycle()).as("%s", amount).isNull();
            assertThat(config.plans()).as("%s", amount).isEmpty();
            assertThat(config.prepaid()).isTrue();
        }
    }

    @Test
    void unresolvedAmountPlaceholderCloses() {
        Map<String, String> values = BudgetFixture.prepaidSettings();
        AiBudgetConfig config = AiBudgetConfig.read(name -> {
            if (name.equals("fit.trainer.cost.prepaid.available-usd")) {
                throw new IllegalArgumentException("Could not resolve placeholder");
            }
            return values.get(name.substring(AiBudgetConfig.PREFIX.length()));
        });

        assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
    }

    /** 무료 지급 금액은 선불 금액을 대신하지 못하고, 선불 금액은 무료 지급 방식에 아무 영향이 없다. */
    @Test
    void theAmountBelongsToPrepaidOnly() {
        assertThat(BudgetFixture.prepaid("prepaid.available-usd", null, "cycle.grant-usd", "53").problem())
            .isEqualTo(BudgetBlock.CONFIG_INVALID);

        for (String amount : List.of("44.08", "1", "garbage")) {
            assertThat(BudgetFixture.config("prepaid.available-usd", amount)).isEqualTo(BudgetFixture.config());
        }
    }

    // ---------------------------------------------------------------- 외부 시험 몫

    @Test
    void theExternalTestReservationIsAbsentByDefaultAndNeverChangesTheCycle() {
        assertThat(BudgetFixture.prepaid().externalTest()).isZero();

        for (String amount : List.of("0.01", "4.99", "5", "5.0", "5.00")) {
            AiBudgetConfig config = BudgetFixture.prepaid(AiBudgetConfig.EXTERNAL_TEST, amount);

            assertThat(config.problem()).as(amount).isNull();
            assertThat(config.externalTest()).as(amount).isEqualTo(BudgetMoney.cents(amount));
            assertThat(config.cycle()).as(amount).isEqualTo(BudgetCycle.prepaid(44_080_000));
        }
    }

    /** 적혀 있지만 읽을 수 없거나 5.00 을 넘으면, 떼지 않은 것으로 보고 계속 쓰지 않고 닫는다. */
    @Test
    void anInvalidExternalTestReservationCloses() {
        for (String amount : new String[] {"", " ", "0", "0.00", "5.01", "5.001", "5.000", "6", "44.08", "-1", "-5.00",
            "+5", " 5.00", "5.00 ", "5,00", "$5.00", "5e0", "5.", ".5", "NaN", "true", "\uFF15"}) {
            AiBudgetConfig config = BudgetFixture.prepaid(AiBudgetConfig.EXTERNAL_TEST, amount);

            assertThat(config.problem()).as("%s", amount).isEqualTo(BudgetBlock.CONFIG_INVALID);
            assertThat(config.cycle()).as("%s", amount).isNull();
            assertThat(config.externalTest()).as("%s", amount).isZero();
        }
    }

    @Test
    void anUnresolvedExternalTestPlaceholderCloses() {
        Map<String, String> values = BudgetFixture.prepaidSettings();
        AiBudgetConfig config = AiBudgetConfig.read(name -> {
            if (name.equals("fit.trainer.cost.prepaid.external-test-reservation-usd")) {
                throw new IllegalArgumentException("Could not resolve placeholder");
            }
            return values.get(name.substring(AiBudgetConfig.PREFIX.length()));
        });

        assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
    }

    @Test
    void theGrantModeIgnoresTheExternalTestReservation() {
        for (String amount : List.of("5.00", "100", "garbage")) {
            assertThat(BudgetFixture.config(AiBudgetConfig.EXTERNAL_TEST, amount)).isEqualTo(BudgetFixture.config());
        }
    }

    @Test
    void theExternalTestEnvironmentVariableReachesTheProperty() {
        Map<String, Object> variables = new HashMap<>();
        BudgetFixture.prepaidSettings().forEach((key, value) -> variables.put(AiBudgetConfig.PREFIX + key, value));
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("synthetic", variables));
        assertThat(AiBudgetConfig.read(environment::getProperty).externalTest()).isZero();

        variables.put("FIT_TRAINER_COST_PREPAID_EXTERNAL_TEST_RESERVATION_USD", "5.00");
        assertThat(AiBudgetConfig.read(environment::getProperty).externalTest()).isEqualTo(5_000_000);
    }

    // ---------------------------------------------------------------- 확인과 방식

    @ParameterizedTest
    @ValueSource(strings = {
        "evidence.prepaid-approved", "evidence.autoreload-disabled", "evidence.usage", "evidence.prices"})
    void everyPrepaidConfirmationIsRequired(String key) {
        for (String value : new String[] {null, "", "false", "TRUE", "yes", "1", "true "}) {
            AiBudgetConfig config = BudgetFixture.prepaid(key, value);
            assertThat(config.problem()).as(value).isEqualTo(BudgetBlock.UNVERIFIED);
            assertThat(config.cycle()).isNull();
            assertThat(config.prepaid()).isTrue();
        }
    }

    /** 무료 지급용 확인이 모두 있어도 선불 확인을 대신하지 못하고, 그 반대도 마찬가지다. */
    @Test
    void confirmationsOfOneModeNeverOpenTheOther() {
        assertThat(BudgetFixture.config("mode", "PREPAID").problem()).isEqualTo(BudgetBlock.UNVERIFIED);

        Map<String, String> withoutMode = BudgetFixture.prepaidSettings();
        withoutMode.remove("mode");
        assertThat(read(withoutMode).problem()).isEqualTo(BudgetBlock.UNVERIFIED);

        assertThat(BudgetFixture.config("evidence.paid-disabled", "false", "evidence.prepaid-approved", "true",
            "evidence.autoreload-disabled", "true").problem()).isEqualTo(BudgetBlock.UNVERIFIED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "prepaid", "Prepaid", "PREPAID ", " PREPAID", "GRANT", "LEGACY", "POSTPAID", "true",
        "${FIT_TRAINER_COST_MODE}"})
    void unknownModeClosesInsteadOfFallingBackToTheGrant(String mode) {
        for (AiBudgetConfig config : List.of(
            BudgetFixture.config("mode", mode), BudgetFixture.prepaid("mode", mode))) {
            assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
            assertThat(config.cycle()).isNull();
            assertThat(config.plans()).isEmpty();
            assertThat(config.prepaid()).isFalse();
        }
    }

    @Test
    void unresolvedModePlaceholderClosesInsteadOfFallingBackToTheGrant() {
        Map<String, String> values = BudgetFixture.settings();
        AiBudgetConfig config = AiBudgetConfig.read(name -> {
            if (name.equals("fit.trainer.cost.mode")) {
                throw new IllegalArgumentException("Could not resolve placeholder");
            }
            return values.get(name.substring(AiBudgetConfig.PREFIX.length()));
        });

        assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
    }

    @Test
    void enabledIsStillRequired() {
        for (String value : new String[] {null, "", "false", "TRUE"}) {
            AiBudgetConfig config = BudgetFixture.prepaid("enabled", value);
            assertThat(config.enabled()).isFalse();
            assertThat(config.problem()).isEqualTo(BudgetBlock.DISABLED);
        }
    }

    /** 무료 지급 방식에서 남은 값이나 더 큰 값을 적어도 승인된 금액과 기간은 그대로다. */
    @ParameterizedTest
    @CsvSource({
        "cycle.id, personal-20270114", "cycle.starts-at, 2027-01-01T00:00:00Z", "cycle.expires-at, 2027-12-31T00:00:00Z",
        "cycle.grant-usd, 100", "cycle.member-limit-usd, 60", "cycle.trainer-limit-usd, 10", "cycle.external-usd, -5",
        "cycle.reserve-usd, garbage", "evidence.paid-disabled, false", "evidence.cycle, false"
    })
    void leftoverGrantSettingsCannotChangeTheAuthorization(String key, String value) {
        AiBudgetConfig config = BudgetFixture.prepaid(key, value);

        assertThat(config.problem()).isNull();
        assertThat(config.cycle()).isEqualTo(BudgetCycle.prepaid(44_080_000));
    }

    @ParameterizedTest
    @CsvSource({
        "features.diet.model, ''", "features.diet.model, a model",
        "features.diet.input-usd-per-million, ''", "features.diet.input-usd-per-million, 0",
        "features.diet.output-usd-per-million, -1", "features.diet.output-usd-per-million, NaN",
        "features.diet.output-usd-per-million, 0.0000001",
        // 토큰 상한은 낮출 수만 있다.
        "features.diet.max-input, 49153", "features.diet.max-output, 2049", "features.routine.max-input, 98305",
        "features.workout.max-output, 1537", "features.supplement.max-input, 0"
    })
    void invalidPricingOrLoosenedCapsCloseEverything(String key, String value) {
        AiBudgetConfig config = BudgetFixture.prepaid(key, value);

        assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
        assertThat(config.cycle()).isNull();
        assertThat(config.plans()).isEmpty();
    }

    @Test
    void prepaidWithoutAnyPricedFeatureIsInvalid() {
        Map<String, String> values = BudgetFixture.prepaidSettings();
        values.keySet().removeIf(key -> key.startsWith("features."));

        assertThat(read(values).problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
    }

    @Test
    void theGrantModeCannotUseThePrepaidId() {
        AiBudgetConfig config = BudgetFixture.config("cycle.id", "fitcore-prepaid-20261229");

        assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
        assertThat(config.cycle()).isNull();
    }

    @Test
    void absentModeKeepsTheGrantModeAsItWas() {
        AiBudgetConfig config = BudgetFixture.config();

        assertThat(config.prepaid()).isFalse();
        assertThat(config.problem()).isNull();
        assertThat(config.cycle().id()).isEqualTo("synthetic-grant-1");
        assertThat(config.cycle().grant()).isEqualTo(100_000_000);
    }

    /** 운영에서 넣는 환경 변수 이름이 실제 Environment 에서 그대로 읽히는지 확인한다. */
    @Test
    void environmentVariableNamesReachTheSameProperties() {
        Map<String, Object> variables = new HashMap<>();
        BudgetFixture.prepaidSettings().forEach((key, value) -> variables.put(
            "FIT_TRAINER_COST_" + key.replace('.', '_').replace('-', '_').toUpperCase(java.util.Locale.ROOT), value));
        assertThat(variables).containsEntry("FIT_TRAINER_COST_PREPAID_AVAILABLE_USD", "44.08");
        assertThat(variables).containsKeys("FIT_TRAINER_COST_ENABLED", "FIT_TRAINER_COST_MODE",
            "FIT_TRAINER_COST_EVIDENCE_PREPAID_APPROVED", "FIT_TRAINER_COST_EVIDENCE_AUTORELOAD_DISABLED",
            "FIT_TRAINER_COST_EVIDENCE_USAGE", "FIT_TRAINER_COST_EVIDENCE_PRICES");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("synthetic", variables));

        AiBudgetConfig config = AiBudgetConfig.read(environment::getProperty);

        assertThat(config.problem()).isNull();
        assertThat(config.cycle()).isEqualTo(BudgetCycle.prepaid(44_080_000));

        variables.remove("FIT_TRAINER_COST_PREPAID_AVAILABLE_USD");
        assertThat(AiBudgetConfig.read(environment::getProperty).problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
    }

    private static AiBudgetConfig read(Map<String, String> values) {
        return AiBudgetConfig.read(key -> values.get(key.substring(AiBudgetConfig.PREFIX.length())));
    }
}
