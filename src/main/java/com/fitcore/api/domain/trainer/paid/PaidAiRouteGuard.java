package com.fitcore.api.domain.trainer.paid;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 자격이나 크레딧이 없거나 AI 서버가 준비되지 않은 요청을 본문 처리 전에 거절한다. 우회를 막는 최종 확인과 예약은
 * PaidAiInterceptor 가 한다.
 */
@Component
@RequiredArgsConstructor
class PaidAiRouteGuard implements HandlerInterceptor, WebMvcConfigurer {
    private final PaidAiGate gate;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // AiRequestLimiter 보다 먼저 실행한다. 데모나 정지된 계정의 요청이 모두가 나눠 쓰는 전역 한도를 소모하지 못한다.
        // AI 서버가 준비되지 않아 거절한 요청도 누구의 한도도 쓰지 않는다.
        registry.addInterceptor(this).addPathPatterns("/api/ai/**", "/api/routines/generate")
            .order(Ordered.HIGHEST_PRECEDENCE);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 미로그인 요청은 SecurityConfig 가 401 로 끊는다. 여기까지 와도 전송 단계에서 거부된다.
        if (handler instanceof HandlerMethod && "POST".equals(request.getMethod())
            && request.getUserPrincipal() != null) {
            gate.requireAccess();
            PaidAiRoute.inbound(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
                .ifPresent(route -> {
                    gate.requireReady(route);
                    if (route.external()) {
                        gate.admit(route, false);
                    }
                });
        }
        return true;
    }
}
