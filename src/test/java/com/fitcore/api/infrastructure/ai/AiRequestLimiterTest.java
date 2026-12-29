package com.fitcore.api.infrastructure.ai;

import java.time.Clock;
import java.util.stream.IntStream;

import com.fitcore.api.domain.trainer.account.TrainerAccess;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiRequestLimiterTest {
    @Test
    void rollingMinuteAndDayExpireIndependentlyAndRejectionsDoNotChargeOtherUsers() {
        Clock clock = mock(Clock.class);
        var limiter = new AiRequestLimiter(1, 2, 2, 3, mock(TrainerAccess.class), clock);
        assertThat(limiter.reserve("a")).isZero();
        assertThat(limiter.reserve("a")).isEqualTo(60_000);
        assertThat(limiter.reserve("b")).isZero();
        assertThat(limiter.reserve("c")).isEqualTo(60_000);
        when(clock.millis()).thenReturn(60_000L);
        assertThat(limiter.reserve("a")).isZero();
        assertThat(limiter.reserve("b")).isEqualTo(86_340_000L);
        when(clock.millis()).thenReturn(86_400_000L);
        assertThat(limiter.reserve("c")).isZero();
        assertThat(limiter.reserve("a")).isZero();
    }

    @Test
    void parallelAdmissionsShareOnePerUserBudget() {
        var limiter = new AiRequestLimiter(3, 20, 10, 40, mock(TrainerAccess.class), mock(Clock.class));
        long accepted = IntStream.range(0, 10).parallel().filter(i -> limiter.reserve("a") == 0).count();
        assertThat(accepted).isEqualTo(3);
        assertThat(limiter.reserve("b")).isZero();
    }

    @Test
    void theOwnerUsesOnlyTheGlobalBudgetAndIsStoppedByItLikeEveryoneElse() {
        Clock clock = mock(Clock.class);
        var limiter = new AiRequestLimiter(1, 1, 3, 4, mock(TrainerAccess.class), clock);
        for (int call = 0; call < 3; call++) {
            assertThat(limiter.reserveGlobal()).isZero();
        }
        assertThat(limiter.reserveGlobal()).isEqualTo(60_000);
        assertThat(limiter.reserve("a")).isEqualTo(60_000);
        when(clock.millis()).thenReturn(60_000L);
        assertThat(limiter.reserve("a")).isZero();
        assertThat(limiter.reserveGlobal()).as("The rolling day is shared too").isEqualTo(86_340_000L);
    }
}
