package com.fitcore.api.global.auth.email;

import java.time.Clock;
import java.time.Duration;

import org.springframework.test.util.ReflectionTestUtils;

/** 기다리지 않고 메모리에 두는 한도와 티켓의 시간을 흘려보낸다. */
final class ReflectionClock {
    private ReflectionClock() {
    }

    /** 부를 때마다 메일을 다시 받을 수 있는 시간만큼 앞으로 간다. */
    static void advance(Object target) {
        advance(target, EmailAuthLimiter.RESEND_AFTER);
    }

    static void advance(Object target, Duration time) {
        Clock clock = (Clock) ReflectionTestUtils.getField(target, "clock");
        ReflectionTestUtils.setField(target, "clock", Clock.offset(clock, time));
    }

    static void restore(Object target) {
        ReflectionTestUtils.setField(target, "clock", Clock.systemUTC());
    }
}
