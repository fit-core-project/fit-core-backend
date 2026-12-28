package com.fitcore.api.domain.trainer.cost;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * 외부에서 확인해 넣는 지급 주기와 단가. 하나라도 빠지거나 잘못되면 기동은 되고 예약만 모두 막힌다.
 *
 * @param problem 예약을 막는 이유. 없으면 null
 * @param cycle   확인됐고 올바른 주기. 아니면 null
 */
record AiBudgetConfig(boolean enabled, BudgetBlock problem, BudgetCycle cycle, List<FeaturePlan> plans) {
    static final String PREFIX = "fit.trainer.cost.";

    private static final List<String> EVIDENCE =
        List.of("evidence.cycle", "evidence.usage", "evidence.prices", "evidence.paid-disabled");
    private static final String CYCLE_ID = "[a-z0-9][a-z0-9._-]{2,63}";
    private static final String MODEL = "[A-Za-z0-9][A-Za-z0-9._:-]{0,79}";
    private static final Duration MAX_PERIOD = Duration.ofDays(366);
    private static final long MAX_GRANT = BudgetMoney.cents("100");
    private static final long MIN_QA_HELD = BudgetMoney.cents("15");

    static AiBudgetConfig read(UnaryOperator<String> properties) {
        UnaryOperator<String> values = key -> {
            try {
                String value = properties.apply(PREFIX + key);
                return value == null ? "" : value;
            } catch (IllegalArgumentException e) {
                // 채워지지 않은 ${변수}. 예산 설정 때문에 로그인과 기록까지 멈추지 않도록 빈 값으로 본다.
                return "";
            }
        };
        boolean enabled = "true".equals(values.apply("enabled"));
        if (!EVIDENCE.stream().allMatch(key -> "true".equals(values.apply(key)))) {
            return closed(enabled, BudgetBlock.UNVERIFIED);
        }
        try {
            BudgetCycle cycle = readCycle(values);
            List<FeaturePlan> plans = readPlans(values);
            return new AiBudgetConfig(enabled, enabled ? null : BudgetBlock.DISABLED, cycle, plans);
        } catch (IllegalArgumentException | ArithmeticException | DateTimeException e) {
            return closed(enabled, BudgetBlock.CONFIG_INVALID);
        }
    }

    Optional<FeaturePlan> plan(String feature) {
        return plans.stream().filter(plan -> plan.feature().name().equals(feature)).findFirst();
    }

    private static AiBudgetConfig closed(boolean enabled, BudgetBlock problem) {
        return new AiBudgetConfig(enabled, enabled ? problem : BudgetBlock.DISABLED, null, List.of());
    }

    private static BudgetCycle readCycle(UnaryOperator<String> values) {
        BudgetCycle cycle = new BudgetCycle(
            values.apply("cycle.id"),
            Instant.parse(values.apply("cycle.starts-at")),
            Instant.parse(values.apply("cycle.expires-at")),
            BudgetMoney.cents(values.apply("cycle.grant-usd")),
            BudgetMoney.cents(values.apply("cycle.external-usd")),
            BudgetMoney.cents(values.apply("cycle.qa-held-usd")),
            BudgetMoney.cents(values.apply("cycle.reserve-usd")),
            BudgetMoney.cents(values.apply("cycle.member-limit-usd")),
            BudgetMoney.cents(values.apply("cycle.trainer-limit-usd")));
        require(cycle.id().matches(CYCLE_ID));
        // DB 에는 초 단위로 저장하므로 소수 초를 받으면 다시 읽었을 때 다른 주기로 보인다.
        require(cycle.startsAt().getNano() == 0 && cycle.expiresAt().getNano() == 0);
        require(cycle.expiresAt().isAfter(cycle.startsAt())
            && !cycle.expiresAt().isAfter(cycle.startsAt().plus(MAX_PERIOD)));
        requireApprovedLimits(cycle);
        return cycle;
    }

    /**
     * COST.md 상한. 지급액의 20%(최소 15달러)를 개발·평가로, 10%를 예비로 떼고 나머지를 회원 6 : 트레이너 1 로 나눈다.
     * 100달러면 60/10, 이번 53달러(개발·평가 15, 예비 5.30)면 28.02/4.67 이 센트 단위 최댓값이다.
     */
    private static void requireApprovedLimits(BudgetCycle cycle) {
        long product = cycle.grant() - cycle.qaHeld() - cycle.reserve();
        require(cycle.grant() > 0 && cycle.grant() <= MAX_GRANT);
        require(cycle.qaHeld() >= MIN_QA_HELD && cycle.qaHeld() * 5 >= cycle.grant());
        require(cycle.reserve() * 10 >= cycle.grant());
        require(product > 0 && cycle.memberLimit() * 7 <= product * 6 && cycle.trainerLimit() * 7 <= product);
    }

    private static List<FeaturePlan> readPlans(UnaryOperator<String> values) {
        List<FeaturePlan> plans = new ArrayList<>();
        for (BudgetFeature feature : BudgetFeature.values()) {
            String prefix = "features." + feature.name().toLowerCase(Locale.ROOT) + ".";
            String model = values.apply(prefix + "model");
            String inputPrice = values.apply(prefix + "input-usd-per-million");
            String outputPrice = values.apply(prefix + "output-usd-per-million");
            String maxInput = values.apply(prefix + "max-input");
            String maxOutput = values.apply(prefix + "max-output");
            if (Stream.of(model, inputPrice, outputPrice, maxInput, maxOutput).allMatch(String::isEmpty)) {
                continue;
            }
            require(model.matches(MODEL));
            plans.add(new FeaturePlan(feature, model,
                tokens(maxInput, feature.inputCap()), tokens(maxOutput, feature.outputCap()),
                BudgetMoney.price(inputPrice), BudgetMoney.price(outputPrice)));
        }
        require(!plans.isEmpty());
        return List.copyOf(plans);
    }

    /** 비워 두면 계약 상한을 쓴다. 상한보다 큰 값은 받지 않는다. */
    private static int tokens(String text, int cap) {
        if (text.isEmpty()) {
            return cap;
        }
        require(text.matches("[1-9]\\d{0,5}"));
        int tokens = Integer.parseInt(text);
        require(tokens <= cap);
        return tokens;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("ai budget configuration");
        }
    }
}
