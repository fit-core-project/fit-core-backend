package com.fitcore.api.global.auth;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

import org.springframework.http.HttpMethod;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxEntry;
import com.fitcore.api.domain.trainer.sandbox.SandboxException;
import com.fitcore.api.global.auth.jwt.JwtFilter;

/**
 * 합성 계정으로 전환해 받은 토큰의 요청을 처리한다. JwtFilter 는 이 토큰의 서명을 모르므로 로그인하지 않은 채로 넘긴다.
 *
 * <p>샌드박스 토큰이면 그 합성 계정이 되거나 여기서 끝난다. 소유자나 로그인하지 않은 요청으로 이어지지 않으므로, 누구나
 * 부를 수 있는 갱신과 로그아웃도 이 토큰으로는 부를 수 없다. 헤더로 고르는 방식은 SandboxFilter 가 그대로 처리한다.
 */
@RequiredArgsConstructor
public class SandboxTokenFilter extends OncePerRequestFilter {
    /** 전환하면 화면의 모든 요청이 이 토큰으로 온다. AI 화면이 여기에 묻고, 답은 기능 이름뿐이라 연다. */
    private static final PathPatternRequestMatcher AI_READINESS =
        PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/v1/ai/readiness");

    private final OwnerSandboxEntry sandbox;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        boolean signedIn = SecurityContextHolder.getContext().getAuthentication() != null;
        String token = signedIn ? null : JwtFilter.bearerToken(request);

        SandboxPrincipal principal;
        try {
            principal = token == null ? null : sandbox.resume(token).orElse(null);
            // 오류 재디스패치의 경로는 /error 다. 원래 요청은 이미 확인했다.
            if (principal != null && request.getDispatcherType() != DispatcherType.ERROR) {
                requireUsable(request);
            }
        } catch (SandboxException e) {
            SandboxFilter.refuse(response, e);
            return;
        }
        if (principal != null) {
            SandboxFilter.actAs(principal, principal.getUser().getSandboxPersona(), response);
        }
        chain.doFilter(request, response);
    }

    /** JwtFilter 는 재디스패치에서도 다시 실행되지만 이 토큰을 모른다. 여기서 다시 로그인시켜야 한다. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    /** 건너뛰면 오류 응답이 로그인하지 않은 401 로 바뀐다. */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    /** 두 방식을 섞으면 어느 계정인지 분명하지 않으므로, 헤더는 값과 상관없이 거부한다. */
    private static void requireUsable(HttpServletRequest request) {
        if (request.getHeader(SandboxFilter.HEADER) != null) {
            throw SandboxException.headerMixed();
        }
        if (!SandboxFilter.allows(request) && !AI_READINESS.matches(request)) {
            throw SandboxException.routeBlocked();
        }
    }
}
