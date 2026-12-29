package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.global.auth.email.EmailChallengeStore.Purpose;

class EmailAuthLimiterTest {
    private final EmailAuthLimiter limiter = new EmailAuthLimiter(100);

    @BeforeEach
    void stopTheClock() {
        ReflectionTestUtils.setField(limiter, "clock", Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    }

    @Test
    void oneAddressGetsAMailAMinuteAndFiveAnHourForEachPurpose() {
        for (int i = 0; i < 5; i++) {
            limiter.mail(Purpose.SIGNUP, "a", "client-" + i);
            assertLimited(() -> limiter.mail(Purpose.SIGNUP, "a", "elsewhere"), i < 4 ? 60 : 3360);
            ReflectionClock.advance(limiter);
        }
        assertLimited(() -> limiter.mail(Purpose.SIGNUP, "a", "elsewhere"), 3300);
        assertThatCode(() -> limiter.mail(Purpose.RESET, "a", "elsewhere")).doesNotThrowAnyException();
        assertThatCode(() -> limiter.mail(Purpose.SIGNUP, "b", "elsewhere")).doesNotThrowAnyException();

        ReflectionClock.advance(limiter, Duration.ofSeconds(3300));
        assertThatCode(() -> limiter.mail(Purpose.SIGNUP, "a", "elsewhere")).doesNotThrowAnyException();
    }

    @Test
    void oneClientAndTheWholeServerHaveTheirOwnMailLimits() {
        for (int i = 0; i < 60; i++) {
            limiter.mail(Purpose.SIGNUP, "address-" + i, "client");
        }
        assertLimited(() -> limiter.mail(Purpose.SIGNUP, "another", "client"), 3600);
        for (int i = 0; i < 40; i++) { // 거부한 요청은 전체 한도에서 빠진다.
            limiter.mail(Purpose.SIGNUP, "other-" + i, "client-" + i);
        }
        assertLimited(() -> limiter.mail(Purpose.SIGNUP, "last", "new client"), 3600);
    }

    @Test
    void theRightPasswordClearsOnlyThePersonsOwnLimit() {
        for (int round = 0; round < 5; round++) {
            for (int i = 0; i < 10; i++) {
                limiter.login("a", "home");
            }
            if (round < 4) {
                assertLimited(() -> limiter.login("a", "home"), 900);
            }
            limiter.loggedIn("a", "home");
        }
        assertLimited(() -> limiter.login("a", "home"), 3600); // 주소 하나에 한 시간 50번
        assertThatCode(() -> limiter.login("b", "home")).doesNotThrowAnyException();
    }

    @Test
    void oldEntriesAreForgotten() {
        limiter.login("a", "home");
        limiter.activation("home");
        ReflectionClock.advance(limiter, Duration.ofHours(1));
        limiter.removeOld();
        assertThat(ReflectionTestUtils.getField(limiter, "byKey")).asInstanceOf(MAP).isEmpty();
    }

    private static void assertLimited(ThrowingCallable call, long seconds) {
        assertThatThrownBy(call).isInstanceOfSatisfying(EmailAuthException.class, e -> {
            assertThat(e.getCode()).isEqualTo("RATE_LIMITED");
            assertThat(e.getRetryAfter()).isEqualTo(seconds);
        });
    }
}
