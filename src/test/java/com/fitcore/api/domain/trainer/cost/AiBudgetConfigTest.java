package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 설정이 하나라도 빠지거나 승인된 상한을 넘으면 닫힌다. */
class AiBudgetConfigTest {

    @Test
    void nothingConfiguredMeansDisabled() {
        AiBudgetConfig config = AiBudgetConfig.read(key -> null);

        assertThat(config.enabled()).isFalse();
        assertThat(config.problem()).isEqualTo(BudgetBlock.DISABLED);
        assertThat(config.cycle()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"evidence.cycle", "evidence.usage", "evidence.prices", "evidence.paid-disabled"})
    void everyPieceOfEvidenceIsRequired(String key) {
        for (String value : new String[] {"", "false", "TRUE", "yes", "1"}) {
            AiBudgetConfig config = BudgetFixture.config(key, value);
            assertThat(config.problem()).as(value).isEqualTo(BudgetBlock.UNVERIFIED);
            assertThat(config.cycle()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cycle.id", "cycle.starts-at", "cycle.expires-at", "cycle.grant-usd", "cycle.external-usd",
        "cycle.qa-held-usd", "cycle.reserve-usd", "cycle.member-limit-usd", "cycle.trainer-limit-usd",
        "features.diet.model", "features.diet.input-usd-per-million", "features.diet.output-usd-per-million"})
    void everyValueIsMandatory(String key) {
        assertInvalid(key, "");
    }

    @ParameterizedTest
    @CsvSource({
        "cycle.id, Synthetic-Grant", "cycle.id, a b c",
        "cycle.expires-at, 2027-01-01T00:00:00", "cycle.expires-at, 2027-01-01", "cycle.expires-at, 2026-12-01T00:00:00Z",
        "cycle.expires-at, 2027-01-01T00:00:00.5Z", "cycle.expires-at, 2028-01-01T00:00:00Z",
        "cycle.external-usd, -1", "cycle.external-usd, 1e1", "cycle.external-usd, 0.001", "cycle.external-usd, NaN",
        "cycle.external-usd, '1,5'", "cycle.external-usd, ' 1'", "cycle.external-usd, ١",
        "features.diet.model, a model", "features.diet.input-usd-per-million, 0",
        "features.diet.output-usd-per-million, 0.0000001", "features.diet.input-usd-per-million, -1",
        "features.diet.max-input, 49153", "features.diet.max-output, 2049", "features.diet.max-input, 0",
        "features.diet.max-input, 1000.5"
    })
    void malformedValuesAreRejected(String key, String value) {
        assertInvalid(key, value);
    }

    @ParameterizedTest
    @CsvSource({
        "cycle.member-limit-usd, 60.01", "cycle.trainer-limit-usd, 10.01", "cycle.qa-held-usd, 19.99",
        "cycle.reserve-usd, 9.99", "cycle.grant-usd, 100.01"
    })
    void approvedSharesOfAFullGrantCannotBeExceeded(String key, String value) {
        assertInvalid(key, value);
    }

    /** COST.md 의 이번 지급분 숫자가 그대로 통과하고 1센트만 넘어도 닫힌다. */
    @Test
    void theCurrentGrantAllowsExactlyTheApprovedAmounts() {
        assertThat(currentGrant("cycle.reserve-usd", "5.30").problem()).isNull();
        assertThat(currentGrant("cycle.member-limit-usd", "28.03").problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
        assertThat(currentGrant("cycle.trainer-limit-usd", "4.68").problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
        assertThat(currentGrant("cycle.qa-held-usd", "14.99").problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
        assertThat(currentGrant("cycle.reserve-usd", "5.29").problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
    }

    /** Environment 는 채워지지 않은 ${변수} 를 만나면 예외를 던진다. 기동을 막지 않고 닫혀야 한다. */
    @ParameterizedTest
    @CsvSource({"enabled, DISABLED", "evidence.cycle, UNVERIFIED", "cycle.expires-at, CONFIG_INVALID",
        "features.diet.model, CONFIG_INVALID"})
    void unresolvedPlaceholdersCloseTheBudgetInsteadOfFailingStartup(String key, BudgetBlock expected) {
        Map<String, String> values = BudgetFixture.settings();
        AiBudgetConfig config = AiBudgetConfig.read(name -> {
            if (name.equals(AiBudgetConfig.PREFIX + key)) {
                throw new IllegalArgumentException("Could not resolve placeholder");
            }
            return values.get(name.substring(AiBudgetConfig.PREFIX.length()));
        });

        assertThat(config.problem()).isEqualTo(expected);
    }

    @Test
    void unpricedFeaturesStayClosedAndOmittedCapsUseTheContract() {
        // 토큰 상한만 남은 기능은 단가를 빠뜨린 것으로 본다.
        assertThat(BudgetFixture.config(
            "features.routine.model", "", "features.routine.input-usd-per-million", "",
            "features.routine.output-usd-per-million", "").problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);

        AiBudgetConfig config = BudgetFixture.config(
            "features.routine.model", "", "features.routine.input-usd-per-million", "",
            "features.routine.output-usd-per-million", "",
            "features.routine.max-input", "", "features.routine.max-output", "",
            "features.diet.max-input", "", "features.diet.max-output", "",
            "features.image.model", "synthetic-model");

        assertThat(config.problem()).isNull();
        assertThat(config.plan("ROUTINE")).isEmpty();
        assertThat(config.plan("IMAGE")).isEmpty();
        assertThat(config.plan("diet")).isEmpty();
        assertThat(config.plan(null)).isEmpty();
        FeaturePlan diet = config.plan("DIET").orElseThrow();
        assertThat(diet.maxInput()).isEqualTo(49_152);
        assertThat(diet.maxOutput()).isEqualTo(2_048);
    }

    @Test
    void costsRoundUpAndAmountsPrintExactly() {
        long input = BudgetMoney.price("0.15");
        long output = BudgetMoney.price("0.6");

        assertThat(BudgetMoney.cost(input, output, 1, 1)).isEqualTo(1);
        assertThat(BudgetMoney.cost(input, output, 7, 3)).isEqualTo(3);
        assertThat(BudgetMoney.cost(input, output, 20, 0)).isEqualTo(3);
        assertThat(BudgetMoney.cost(input, output, 98_304, 4_096)).isEqualTo(17_204);
        assertThat(BudgetMoney.usd(BudgetMoney.cents("28.02"))).isEqualTo("28.02");
        assertThat(BudgetMoney.usd(BudgetMoney.cents("100"))).isEqualTo("100.00");
        assertThat(BudgetMoney.usd(17_204)).isEqualTo("0.017204");
        assertThat(BudgetMoney.usd(0)).isEqualTo("0.00");
    }

    private static AiBudgetConfig currentGrant(String key, String value) {
        return BudgetFixture.config(
            "cycle.grant-usd", "53", "cycle.external-usd", "2.79", "cycle.qa-held-usd", "15",
            "cycle.reserve-usd", "5.30", "cycle.member-limit-usd", "28.02", "cycle.trainer-limit-usd", "4.67",
            key, value);
    }

    private static void assertInvalid(String key, String value) {
        AiBudgetConfig config = BudgetFixture.config(key, value);
        assertThat(config.problem()).isEqualTo(BudgetBlock.CONFIG_INVALID);
        assertThat(config.cycle()).isNull();
        assertThat(config.plans()).isEmpty();
    }
}
