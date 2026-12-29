package com.fitcore.api.global.auth.proof;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class LoginProofStoreTest {
    private static final Instant START = Instant.parse("2026-12-29T03:00:00Z");

    private final LoginProofStore proofs = new LoginProofStore();

    @BeforeEach
    void setUp() {
        after(Duration.ZERO);
    }

    @Test
    void aCodeIsRandomAndWorksOnce() {
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            String code = proofs.issue("jwt-" + i);
            assertThat(code).matches("[A-Za-z0-9_-]{43}");
            assertThat(codes.add(code)).isTrue();
            assertThat(proofs.redeem(code)).isEqualTo("jwt-" + i);
            assertThat(refusal(code)).isEqualTo("LOGIN_PROOF_USED");
        }
    }

    @Test
    void unknownCodesAreInvalidAndDoNotSpendOthers() {
        String code = proofs.issue("jwt");
        for (String wrong : List.of("", "jwt", code + "A", code.substring(1), " " + code, code + "=", "A".repeat(43))) {
            assertThat(refusal(wrong)).isEqualTo("LOGIN_PROOF_INVALID");
        }
        assertThat(proofs.redeem(code)).isEqualTo("jwt");
    }

    @Test
    void codesEndAfterTwoMinutesWhetherUsedOrNot() {
        String unused = proofs.issue("jwt-1");
        String used = proofs.issue("jwt-2");
        String last = proofs.issue("jwt-3");
        proofs.redeem(used);

        after(Duration.ofMinutes(2).minusMillis(1));
        assertThat(proofs.redeem(last)).isEqualTo("jwt-3");
        assertThat(refusal(used)).isEqualTo("LOGIN_PROOF_USED");

        after(Duration.ofMinutes(2));
        assertThat(refusal(unused)).isEqualTo("LOGIN_PROOF_INVALID");
        assertThat(refusal(used)).isEqualTo("LOGIN_PROOF_INVALID");
    }

    /** 메모리에는 코드 원문이 없고, 쓰거나 만료된 로그인의 토큰도 남지 않는다. */
    @Test
    void memoryHoldsNoCodeAndDropsSpentOrExpiredLogins() {
        String spent = proofs.issue("jwt-spent");
        String pending = proofs.issue("jwt-pending");
        proofs.redeem(spent);
        assertThat(memory().toString()).contains("jwt-pending").doesNotContain("jwt-spent", spent, pending);

        after(Duration.ofMinutes(2));
        proofs.removeExpired();
        assertThat(memory()).isEmpty();
    }

    @Test
    void theOldestCodeMakesRoomWhenFull() {
        String oldest = proofs.issue("jwt-oldest");
        String second = proofs.issue("jwt-second");
        for (int i = 2; i <= LoginProofStore.CAPACITY; i++) {
            proofs.issue("jwt");
        }
        assertThat(memory()).hasSize(LoginProofStore.CAPACITY);
        assertThat(refusal(oldest)).isEqualTo("LOGIN_PROOF_INVALID");
        assertThat(proofs.redeem(second)).isEqualTo("jwt-second");
    }

    @RepeatedTest(20)
    void onlyOneOfManySimultaneousUsesSucceeds() throws Exception {
        String code = proofs.issue("jwt");
        int callers = 8;
        CyclicBarrier start = new CyclicBarrier(callers);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        return proofs.redeem(code);
                    } catch (LoginProofException e) {
                        return e.getCode();
                    }
                }));
            }
            List<String> outcomes = new ArrayList<>();
            for (Future<String> result : results) {
                outcomes.add(result.get(10, TimeUnit.SECONDS));
            }
            assertThat(outcomes).containsOnly("jwt", "LOGIN_PROOF_USED").containsOnlyOnce("jwt");
        } finally {
            pool.shutdownNow();
        }
    }

    private String refusal(String code) {
        return catchThrowableOfType(LoginProofException.class, () -> proofs.redeem(code)).getCode();
    }

    private Map<?, ?> memory() {
        return (Map<?, ?>) ReflectionTestUtils.getField(proofs, "byHash");
    }

    private void after(Duration elapsed) {
        ReflectionTestUtils.setField(proofs, "clock", Clock.fixed(START.plus(elapsed), ZoneOffset.UTC));
    }
}
