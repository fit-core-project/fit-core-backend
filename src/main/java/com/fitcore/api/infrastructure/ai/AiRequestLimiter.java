package com.fitcore.api.infrastructure.ai;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * Rolling budgets shared by all paid POST routes in this JVM, including the legacy routine route.
 * Only the verified owner has no budget of their own, as themselves or as an account of their own sandbox. The global
 * budget still applies to them.
 */
@Component
public class AiRequestLimiter implements HandlerInterceptor {
    private static final long MINUTE = 60_000L;
    private static final long DAY = 86_400_000L;
    private final int userPerMinute;
    private final int userPerDay;
    private final Clock clock;
    private final Budget global;
    private final TrainerAccess access;
    private final Map<String, Budget> users = new HashMap<>();

    @Autowired
    public AiRequestLimiter(@Value("${ai.limits.user-per-minute:12}") int userPerMinute,
                            @Value("${ai.limits.user-per-day:120}") int userPerDay,
                            @Value("${ai.limits.global-per-minute:60}") int globalPerMinute,
                            @Value("${ai.limits.global-per-day:1500}") int globalPerDay,
                            TrainerAccess access) {
        this(userPerMinute, userPerDay, globalPerMinute, globalPerDay, access, Clock.systemUTC());
    }

    AiRequestLimiter(int userPerMinute, int userPerDay, int globalPerMinute, int globalPerDay, TrainerAccess access,
                     Clock clock) {
        if (userPerMinute < 1 || userPerDay < 1 || globalPerMinute < 1 || globalPerDay < 1) {
            throw new IllegalArgumentException("AI request limits must be positive");
        }
        this.userPerMinute = userPerMinute;
        this.userPerDay = userPerDay;
        this.global = new Budget(globalPerMinute, globalPerDay);
        this.access = access;
        this.clock = clock;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!"POST".equals(request.getMethod()) || request.getUserPrincipal() == null) {
            return true; // Authentication is enforced by SecurityConfig before MVC.
        }
        var principal = request.getUserPrincipal();
        Authentication login = principal instanceof Authentication auth ? auth : null;
        String userId = login != null && login.getPrincipal() instanceof PrincipalDetails details
            ? details.getUser().getUserId() : principal.getName();
        boolean unlimited = access.activeOwner(login) || access.ownSandboxTrainer(userId)
            || access.ownSandboxMember(userId);
        long delay = unlimited ? reserveGlobal() : reserve(userId);
        if (delay == 0) return true;

        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString((delay + 999) / 1000));
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("""
            {"status":429,"error":"TOO_MANY_REQUESTS","code":"AI_RATE_LIMIT","message":"잠시 후 다시 시도해 주세요."}
            """);
        return false;
    }

    // Only accepted requests consume budget. The global daily limit also bounds the map.
    synchronized long reserve(String userId) {
        long now = clock.millis();
        long globalDelay = global.delay(now);
        if (globalDelay > 0) return globalDelay;
        if (!users.containsKey(userId)) {
            users.values().removeIf(budget -> budget.day.getLast() <= now - DAY);
        }
        Budget user = users.computeIfAbsent(userId, key -> new Budget(userPerMinute, userPerDay));
        long userDelay = user.delay(now);
        if (userDelay > 0) return userDelay;
        user.record(now);
        global.record(now);
        return 0;
    }

    /** For the verified owner and their sandbox accounts. No per-user budget is read or written. */
    synchronized long reserveGlobal() {
        long now = clock.millis();
        long delay = global.delay(now);
        if (delay == 0) global.record(now);
        return delay;
    }

    private static final class Budget {
        private final int perMinute;
        private final int perDay;
        private final ArrayDeque<Long> minute = new ArrayDeque<>();
        private final ArrayDeque<Long> day = new ArrayDeque<>();

        Budget(int perMinute, int perDay) {
            this.perMinute = perMinute;
            this.perDay = perDay;
        }

        long delay(long now) {
            while (!minute.isEmpty() && minute.getFirst() <= now - MINUTE) minute.removeFirst();
            while (!day.isEmpty() && day.getFirst() <= now - DAY) day.removeFirst();
            return Math.max(minute.size() >= perMinute ? minute.getFirst() + MINUTE - now : 0,
                day.size() >= perDay ? day.getFirst() + DAY - now : 0);
        }

        void record(long now) {
            minute.addLast(now);
            day.addLast(now);
        }
    }
}
