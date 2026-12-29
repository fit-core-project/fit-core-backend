package com.fitcore.api.global.auth.email;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 로그인하지 않고 부르는 요청의 한도. 이 JVM 안에서만 세며 성공과 실패를 모두 센다. 계정이 있는지와 상관없이 똑같이 센다.
 *
 * <p>client 는 프록시가 알려 준 주소라 꾸며 낼 수 있다. 그래서 이메일 주소마다의 한도와 메일 전체 한도를 따로 둔다.
 */
@Component
class EmailAuthLimiter {
    static final Duration RESEND_AFTER = Duration.ofMinutes(1);
    private static final Duration QUARTER = Duration.ofMinutes(15);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final int MAX_CLIENT_LENGTH = 100;

    private final int mailPerHour;
    private final Map<String, Hits> byKey = new HashMap<>();
    private Clock clock = Clock.systemUTC();

    private record Limit(String key, int max, Duration window) {
    }

    private record Hits(ArrayDeque<Long> times, long windowMillis) {
        private Hits dropOld(long now) {
            while (!times.isEmpty() && times.getFirst() <= now - windowMillis) {
                times.removeFirst();
            }
            return this;
        }
    }

    EmailAuthLimiter(@Value("${app.mail.global-per-hour:300}") int mailPerHour) {
        this.mailPerHour = Math.max(1, mailPerHour);
    }

    void mail(EmailChallengeStore.Purpose purpose, String email, String client) {
        acquire(List.of(
            new Limit("mail-minute:" + purpose + ":" + email, 1, RESEND_AFTER),
            new Limit("mail-hour:" + purpose + ":" + email, 5, HOUR),
            new Limit("mail-client:" + shorten(client), 60, HOUR),
            new Limit("mail-all", mailPerHour, HOUR)));
    }

    void login(String email, String client) {
        acquire(List.of(
            new Limit(loginKey(email, client), 10, QUARTER),
            new Limit("login-email:" + email, 50, HOUR),
            new Limit("login-client:" + shorten(client), 200, QUARTER)));
    }

    /** 맞는 비밀번호로 들어온 사람은 다음 로그인에서 막히지 않게 한다. 주소 전체의 한도는 그대로 둔다. */
    synchronized void loggedIn(String email, String client) {
        byKey.remove(loginKey(email, client));
    }

    /** 코드 확인과 소셜 가입 시작. */
    void activation(String client) {
        acquire(List.of(new Limit("activation-client:" + shorten(client), 120, HOUR)));
    }

    /** 하나라도 넘으면 어느 것도 세지 않는다. */
    private synchronized void acquire(List<Limit> limits) {
        long now = clock.millis();
        long wait = 0;
        for (Limit limit : limits) {
            Hits hits = byKey.get(limit.key());
            if (hits != null && hits.dropOld(now).times().size() >= limit.max()) {
                wait = Math.max(wait, hits.times().getFirst() + hits.windowMillis() - now);
            }
        }
        if (wait > 0) {
            throw EmailAuthException.rateLimited((wait + 999) / 1000);
        }
        for (Limit limit : limits) {
            byKey.computeIfAbsent(limit.key(), key -> new Hits(new ArrayDeque<>(), limit.window().toMillis()))
                .times().addLast(now);
        }
    }

    @Scheduled(fixedDelay = 5, initialDelay = 5, timeUnit = TimeUnit.MINUTES)
    synchronized void removeOld() {
        long now = clock.millis();
        byKey.values().removeIf(hits -> hits.dropOld(now).times().isEmpty());
    }

    private static String loginKey(String email, String client) {
        return "login:" + email + ":" + shorten(client);
    }

    private static String shorten(String client) {
        return client == null ? "" : client.substring(0, Math.min(client.length(), MAX_CLIENT_LENGTH));
    }
}
