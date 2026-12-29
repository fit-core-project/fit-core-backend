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
 * <p>mode 속성이 없으면 무료 지급 방식이고, PREPAID 면 소유자가 승인한 선불 방식이다. 선불 방식은 이름과 기간이 고정된
 * {@link BudgetCycle#prepaid} 만 쓰고 cycle.* 와 무료 지급용 확인 값은 읽지 않는다. 금액은 prepaid.available-usd 로 반드시
 * 적어야 하며 기본값이 없다. 적힌 금액이 그대로 상한이고, 0.01 ~ 44.08 을 벗어나면 줄여 쓰지 않고 닫힌다.
 *
 * <p>prepaid.external-test-reservation-usd 는 이 원장 밖에서 하는 시험에 떼어 둘 몫이다. 속성이 없으면 떼지 않고, 있으면
 * 0.01 ~ 5.00 이어야 한다. cycle 에는 넣지 않으며, 원장에 적는 일은 {@link AiBudgetService#reserveExternalTest} 만 한다.
 *
 * @param prepaid 선불 방식을 골랐는지. 확인이 빠져 닫혀 있어도 true
 * @param problem 예약을 막는 이유. 없으면 null
 * @param cycle   확인됐고 올바른 주기. 아니면 null
 * @param externalTest 선불에서 외부 시험에 떼어 둘 몫. 없으면 0
 */
record AiBudgetConfig(boolean enabled, boolean prepaid, BudgetBlock problem, BudgetCycle cycle, long externalTest,
                      List<FeaturePlan> plans) {
    static final String PREFIX = "fit.trainer.cost.";
    static final String PREPAID = "PREPAID";
    static final String EXTERNAL_TEST = "prepaid.external-test-reservation-usd";

    private static final List<String> EVIDENCE =
        List.of("evidence.cycle", "evidence.usage", "evidence.prices", "evidence.paid-disabled");
    private static final List<String> PREPAID_EVIDENCE =
        List.of("evidence.prepaid-approved", "evidence.autoreload-disabled", "evidence.usage", "evidence.prices");
    private static final String CYCLE_ID = "[a-z0-9][a-z0-9._-]{2,63}";
    private static final String MODEL = "[A-Za-z0-9][A-Za-z0-9._:-]{0,79}";
    private static final Duration MAX_PERIOD = Duration.ofDays(366);
    private static final long MAX_GRANT = BudgetMoney.cents("100");
    private static final long MIN_QA_HELD = BudgetMoney.cents("15");
    private static final long MAX_EXTERNAL_TEST = BudgetMoney.cents("5.00");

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
        String mode = readMode(properties);
        boolean prepaid = PREPAID.equals(mode);
        if (mode != null && !prepaid) {
            return closed(enabled, false, BudgetBlock.CONFIG_INVALID);
        }
        List<String> evidence = prepaid ? PREPAID_EVIDENCE : EVIDENCE;
        if (!evidence.stream().allMatch(key -> "true".equals(values.apply(key)))) {
            return closed(enabled, prepaid, BudgetBlock.UNVERIFIED);
        }
        try {
            BudgetCycle cycle = prepaid
                ? BudgetCycle.prepaid(BudgetMoney.cents(values.apply("prepaid.available-usd"))) : readCycle(values);
            long externalTest = prepaid ? readExternalTest(properties) : 0;
            List<FeaturePlan> plans = readPlans(values);
            return new AiBudgetConfig(enabled, prepaid, enabled ? null : BudgetBlock.DISABLED, cycle, externalTest,
                plans);
        } catch (IllegalArgumentException | ArithmeticException | DateTimeException e) {
            return closed(enabled, prepaid, BudgetBlock.CONFIG_INVALID);
        }
    }

    Optional<FeaturePlan> plan(String feature) {
        return plans.stream().filter(plan -> plan.feature().name().equals(feature)).findFirst();
    }

    /**
     * 이번 호출의 최대 비용을 예약할 수 없는 이유. 선불은 풀 상한과 85%·95% 선을 두지 않고, 어느 풀로 들어오든 정산액과
     * 예약액의 합에 이번 최대 비용을 더해 승인 금액 안에 들 때만 통과한다.
     */
    Optional<BudgetBlock> check(BudgetPosition position, BudgetPool pool, FeaturePlan plan) {
        if (!prepaid) {
            return position.check(pool, plan);
        }
        return plan.maxCost() > prepaidRoom(position) ? Optional.of(BudgetBlock.CYCLE_STOP) : Optional.empty();
    }

    /** 선불에서 모든 풀이 함께 쓰는 남은 금액. */
    static long prepaidRoom(BudgetPosition position) {
        return Math.max(0, position.cycle().grant() - position.used());
    }

    private static AiBudgetConfig closed(boolean enabled, boolean prepaid, BudgetBlock problem) {
        return new AiBudgetConfig(enabled, prepaid, enabled ? problem : BudgetBlock.DISABLED, null, 0, List.of());
    }

    /** 속성이 아예 없을 때만 null 이다. 비어 있거나 채워지지 않은 값은 무료 지급 방식으로 넘기지 않고 모르는 방식으로 본다. */
    private static String readMode(UnaryOperator<String> properties) {
        try {
            return properties.apply(PREFIX + "mode");
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** 속성이 아예 없을 때만 0 이다. 비어 있거나 채워지지 않은 값은 떼지 않은 것으로 넘기지 않고 예외로 닫는다. */
    private static long readExternalTest(UnaryOperator<String> properties) {
        String text = properties.apply(PREFIX + EXTERNAL_TEST);
        if (text == null) {
            return 0;
        }
        long amount = BudgetMoney.cents(text);
        require(amount > 0 && amount <= MAX_EXTERNAL_TEST);
        return amount;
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
        // 선불 승인 이름을 무료 지급으로 등록하지 못하게 한다.
        require(!cycle.id().equals(BudgetCycle.PREPAID_ID));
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
