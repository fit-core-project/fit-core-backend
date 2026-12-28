package com.fitcore.api.domain.trainer.link.service;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Rolling per-user budgets in this JVM, like AiRequestLimiter. Every attempt counts, valid or not. */
@Component
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class InviteRateLimiter {
    private static final long MINUTE = 60_000L;
    private static final long DAY = 86_400_000L;

    enum Action {
        ISSUE(10, 50),
        /** Preview and accept share one budget: both reveal whether a code is valid. */
        CODE(10, 60);

        private final int perMinute;
        private final int perDay;

        Action(int perMinute, int perDay) {
            this.perMinute = perMinute;
            this.perDay = perDay;
        }
    }

    private final Clock clock;
    private final Map<String, ArrayDeque<Long>> hits = new HashMap<>();

    public InviteRateLimiter() {
        this(Clock.systemUTC());
    }

    InviteRateLimiter(Clock clock) {
        this.clock = clock;
    }

    synchronized void acquire(Action action, String userId) {
        long now = clock.millis();
        String key = action + ":" + userId;
        if (!hits.containsKey(key)) {
            hits.values().removeIf(times -> times.getLast() <= now - DAY);
        }
        ArrayDeque<Long> times = hits.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        while (!times.isEmpty() && times.getFirst() <= now - DAY) times.removeFirst();

        long[] lastMinute = times.stream().mapToLong(Long::longValue).filter(time -> time > now - MINUTE).toArray();
        long wait = Math.max(
            lastMinute.length >= action.perMinute ? lastMinute[0] + MINUTE - now : 0,
            times.size() >= action.perDay ? times.getFirst() + DAY - now : 0);
        if (wait > 0) throw new InviteRateLimitException((wait + 999) / 1000);
        times.addLast(now);
    }
}
