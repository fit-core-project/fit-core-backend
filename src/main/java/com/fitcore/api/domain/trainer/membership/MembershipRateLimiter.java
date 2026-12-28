package com.fitcore.api.domain.trainer.membership;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 이 JVM 안에서 사용자별로 세는 요청 한도. V15 InviteRateLimiter 와 같은 방식이며 성공·실패를 모두 센다. */
@Component
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class MembershipRateLimiter {
    private static final long MINUTE = 60_000L;
    private static final long DAY = 86_400_000L;

    enum Action {
        ISSUE(10, 50),
        APPLY(10, 60);

        private final int perMinute;
        private final int perDay;

        Action(int perMinute, int perDay) {
            this.perMinute = perMinute;
            this.perDay = perDay;
        }
    }

    private final Clock clock;
    private final Map<String, ArrayDeque<Long>> hits = new HashMap<>();

    public MembershipRateLimiter() {
        this(Clock.systemUTC());
    }

    MembershipRateLimiter(Clock clock) {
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
        if (wait > 0) throw MembershipException.rateLimited((wait + 999) / 1000);
        times.addLast(now);
    }
}
