package com.fitcore.api.domain.trainer.cost;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 합성 설정. 실제 지급 주기나 단가가 아니다.
 *
 * <p>100달러 주기라 예비 10 과 개발·평가 20 을 뺀 시작 사용률이 30% 이고, 모든 기능의 최대 비용이 정확히 1달러라
 * 경계를 센트 단위로 맞출 수 있다.
 */
final class BudgetFixture {
    static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    static final Instant EXPIRY = Instant.parse("2027-01-01T00:00:00Z");
    static final List<String> FEATURES = List.of("routine", "diet", "workout", "supplement");

    private BudgetFixture() {
    }

    static Map<String, String> settings(String... overrides) {
        Map<String, String> values = new HashMap<>(Map.of(
            "enabled", "true",
            "evidence.cycle", "true",
            "evidence.usage", "true",
            "evidence.prices", "true",
            "evidence.paid-disabled", "true"));
        values.putAll(Map.of(
            "cycle.id", "synthetic-grant-1",
            "cycle.starts-at", START.toString(),
            "cycle.expires-at", EXPIRY.toString(),
            "cycle.grant-usd", "100",
            "cycle.external-usd", "0",
            "cycle.qa-held-usd", "20",
            "cycle.reserve-usd", "10",
            "cycle.member-limit-usd", "60",
            "cycle.trainer-limit-usd", "10"));
        for (String feature : FEATURES) {
            values.putAll(Map.of(
                "features." + feature + ".model", "synthetic-model",
                "features." + feature + ".max-input", "1000",
                "features." + feature + ".max-output", "1000",
                "features." + feature + ".input-usd-per-million", "250",
                "features." + feature + ".output-usd-per-million", "750"));
        }
        for (int i = 0; i < overrides.length; i += 2) {
            values.put(overrides[i], overrides[i + 1]);
        }
        return values;
    }

    static AiBudgetConfig config(String... overrides) {
        return read(settings(overrides));
    }

    /** 선불 방식에 필요한 속성만 있다. 무료 지급용 cycle.* 와 확인 값은 하나도 없다. */
    static Map<String, String> prepaidSettings(String... overrides) {
        Map<String, String> values = settings();
        values.keySet().removeIf(key -> key.startsWith("cycle.") || key.startsWith("evidence."));
        values.putAll(Map.of(
            "mode", "PREPAID",
            "prepaid.available-usd", "44.08",
            "evidence.prepaid-approved", "true",
            "evidence.autoreload-disabled", "true",
            "evidence.usage", "true",
            "evidence.prices", "true"));
        for (int i = 0; i < overrides.length; i += 2) {
            values.put(overrides[i], overrides[i + 1]);
        }
        return values;
    }

    static AiBudgetConfig prepaid(String... overrides) {
        return read(prepaidSettings(overrides));
    }

    private static AiBudgetConfig read(Map<String, String> values) {
        return AiBudgetConfig.read(key -> values.get(key.substring(AiBudgetConfig.PREFIX.length())));
    }

    /** 여러 스레드가 읽으므로 volatile. */
    static final class SettableClock extends Clock {
        private volatile Instant now;

        SettableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
