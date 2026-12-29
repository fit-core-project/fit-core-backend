package com.fitcore.api.global.auth.email;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import java.io.IOException;
import java.util.Optional;

import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 초대 코드로 시작한 소셜 가입의 세션 표시. 표시는 SocialSignups 의 열쇠일 뿐이고 초대 코드는 세션에 두지 않는다.
 * 표시가 없는 소셜 로그인은 새 계정을 만들지 못한다.
 */
public final class SocialSignupSession {
    private static final String MARKER = "social_signup_marker";
    private static final String OPENED = "social_signup_opened";
    private static final String MODE_ATTRIBUTE = "social_signup_mode";

    private SocialSignupSession() {
    }

    public static void start(HttpSession session, String marker) {
        session.setAttribute(MARKER, marker);
        session.setAttribute(OPENED, true);
    }

    /** 표시를 읽으면서 지우고, 이후 실패 처리가 알 수 있게 요청에 남긴다. */
    public static Optional<String> consume(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(MARKER) instanceof String marker)) {
            return Optional.empty();
        }
        clear(session);
        request.setAttribute(MODE_ATTRIBUTE, true);
        return Optional.of(marker);
    }

    /** 표시는 지우지 않는다. 위조된 콜백으로 진행 중인 가입을 끝내지 못하게 한다. */
    public static boolean active(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return request.getAttribute(MODE_ATTRIBUTE) != null
            || session != null && session.getAttribute(MARKER) != null;
    }

    private static void clear(HttpSession session) {
        session.removeAttribute(MARKER);
        session.removeAttribute(OPENED);
    }

    /** 표시를 티켓으로 연 직후의 인증 요청 한 번에만 묶는다. 그만두고 다시 누른 일반 로그인은 표시를 지우고 시작한다. */
    public static final class AuthorizationFilter extends OncePerRequestFilter {
        private final PathPatternRequestMatcher authorization =
            PathPatternRequestMatcher.pathPattern("/oauth2/authorization/{registrationId}");

        @Override
        protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
            HttpSession session = request.getSession(false);
            if (session != null && authorization.matches(request)) {
                if (session.getAttribute(OPENED) == null) {
                    clear(session);
                }
                session.removeAttribute(OPENED);
            }
            chain.doFilter(request, response);
        }
    }
}
