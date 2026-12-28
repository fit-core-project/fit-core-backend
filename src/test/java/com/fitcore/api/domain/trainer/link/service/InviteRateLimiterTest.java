package com.fitcore.api.domain.trainer.link.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.fitcore.api.domain.trainer.link.service.InviteRateLimiter.Action;

class InviteRateLimiterTest {
    private final Clock clock = mock(Clock.class);
    private final InviteRateLimiter limiter = new InviteRateLimiter(clock);

    @Test
    void minuteBudgetIsPerUserAndPerActionAndRollsOver() {
        IntStream.range(0, 10).forEach(i -> limiter.acquire(Action.CODE, "a"));

        assertThat(retryAfter(Action.CODE, "a")).isEqualTo(60);
        assertThatCode(() -> limiter.acquire(Action.CODE, "b")).doesNotThrowAnyException();
        assertThatCode(() -> limiter.acquire(Action.ISSUE, "a")).doesNotThrowAnyException();

        when(clock.millis()).thenReturn(60_000L);
        assertThatCode(() -> limiter.acquire(Action.CODE, "a")).doesNotThrowAnyException();
    }

    @Test
    void slowGuessingStopsAtTheDailyBudget() {
        for (int minute = 0; minute < 6; minute++) {
            when(clock.millis()).thenReturn(minute * 60_000L);
            IntStream.range(0, 10).forEach(i -> limiter.acquire(Action.CODE, "a"));
        }
        when(clock.millis()).thenReturn(3_600_000L);
        assertThat(retryAfter(Action.CODE, "a")).isEqualTo(82_800);

        when(clock.millis()).thenReturn(86_400_000L);
        assertThatCode(() -> limiter.acquire(Action.CODE, "a")).doesNotThrowAnyException();
    }

    @Test
    void parallelAttemptsShareOneBudget() {
        long accepted = IntStream.range(0, 40).parallel().filter(i -> {
            try {
                limiter.acquire(Action.CODE, "a");
                return true;
            } catch (InviteRateLimitException e) {
                return false;
            }
        }).count();
        assertThat(accepted).isEqualTo(10);
    }

    private long retryAfter(Action action, String userId) {
        return catchThrowableOfType(InviteRateLimitException.class, () -> limiter.acquire(action, userId))
            .getRetryAfterSeconds();
    }
}
