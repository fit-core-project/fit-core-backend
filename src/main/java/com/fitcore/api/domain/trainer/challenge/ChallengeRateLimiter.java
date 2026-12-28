package com.fitcore.api.domain.trainer.challenge;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/** 사용자별 분당 쓰기 제한. 별칭 대입과 신고 남발을 늦춘다. JVM 하나 안에서만 센다. */
final class ChallengeRateLimiter {
    private static final int CLEANUP_SIZE = 10_000;

    private record Window(long minute, int count) {
    }

    private final int perMinute;
    private final Clock clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    ChallengeRateLimiter(int perMinute, Clock clock) {
        this.perMinute = perMinute;
        this.clock = clock;
    }

    void check(String userId) {
        long now = clock.millis();
        long minute = now / 60_000;
        if (windows.size() > CLEANUP_SIZE) {
            windows.values().removeIf(window -> window.minute() < minute);
        }
        Window window = windows.merge(userId, new Window(minute, 1),
            (old, first) -> old.minute() == minute ? new Window(minute, old.count() + 1) : first);
        if (window.count() > perMinute) {
            throw ChallengeException.tooManyRequests(60 - (now / 1_000) % 60);
        }
    }
}
