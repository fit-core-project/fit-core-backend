package com.fitcore.api.infrastructure.oauth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 소유자 계정 통합 확인 모드의 세션 표시. 이 모드의 소셜 로그인은 본인 확인만 하고 로그인 토큰을 만들지 않는다.
 * 만료돼도 표시는 남아 있어야 한다. 표시가 사라지면 콜백이 일반 로그인으로 처리되어 토큰이 나간다.
 */
public final class OwnerLinkSession {
    private static final String MARKER = "owner_link_marker";
    private static final String OPENED = "owner_link_opened";
    private static final String MODE_ATTRIBUTE = "owner_link_mode";

    private OwnerLinkSession() {
    }

    /** 확인을 통과한 인증 결과. 우리 사용자가 아니므로 토큰을 만들 수 없다. */
    public static final class Proof implements OAuth2User {
        @Override
        public Map<String, Object> getAttributes() {
            return Map.of();
        }

        @Override
        public Collection<? extends GrantedAuthority> getAuthorities() {
            return List.of();
        }

        @Override
        public String getName() {
            return "owner-link";
        }
    }

    public static void start(HttpSession session, String marker) {
        OAuthLinkSession.consume(session); // 남아 있던 연동 모드와 섞이지 않게 한다.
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

    /** 표시는 지우지 않는다. 위조된 콜백으로 표시만 지워 진짜 콜백을 일반 로그인으로 바꾸지 못하게 한다. */
    public static boolean active(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return request.getAttribute(MODE_ATTRIBUTE) != null
            || session != null && session.getAttribute(MARKER) != null;
    }

    private static void clear(HttpSession session) {
        session.removeAttribute(MARKER);
        session.removeAttribute(OPENED);
    }

    /**
     * 표시를 티켓으로 연 직후의 인증 요청 한 번에만 묶는다. 중간에 그만두고 다시 누른 일반 로그인은 표시를 지우고 시작한다.
     * Spring Security 도 세션에 마지막 인증 요청 하나만 두므로 이전 요청의 콜백은 통과하지 못한다.
     */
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
