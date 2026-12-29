package com.fitcore.api.global.auth;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxService;
import com.fitcore.api.domain.trainer.sandbox.SandboxException;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;

/**
 * 소유자가 헤더로 고른 합성 계정으로 요청 하나를 처리한다. JwtFilter 가 실제 로그인을 확인한 바로 다음에 실행한다.
 *
 * <p>로그인한 요청에 헤더가 있으면 그 계정으로 바꾸거나 거부할 뿐, 원래 소유자로 계속 진행하지 않는다. 그러면 샌드박스에서
 * 쓴 내용이 소유자의 실제 기록에 들어간다. 헤더가 없으면 아무것도 하지 않으므로 헤더를 빼는 것이 곧 나가기다.
 */
@RequiredArgsConstructor
public class SandboxFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-FitCore-Sandbox";

    /** 언제나 소유자 본인으로 처리한다. */
    private static final PathPatternRequestMatcher CONTROL =
        PathPatternRequestMatcher.pathPattern("/api/v1/admin/sandbox/**");

    /** 회원과 트레이너가 쓰는 경로 전부. 여기 없는 경로는 새로 생겨도 막혀 있다. 탈퇴, 로그인 연결, 관리자 경로는 넣지 않는다. */
    private static final List<PathPatternRequestMatcher> ALLOWED = Stream.concat(
        Stream.of("/api/diet-logs/**", "/api/nutrition-targets/**", "/api/programs/**", "/api/routines/**",
                "/api/workouts/**", "/api/ai/**", "/api/trainer/**", "/api/weight/**")
            .map(PathPatternRequestMatcher::pathPattern),
        Stream.of(
            PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/profile/me"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.PUT, "/api/profile/me"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/profile/check-nickname/{nickname}"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/users/**"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/exercises/**"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.GET, "/api/trainer-applications/me"),
            PathPatternRequestMatcher.pathPattern(HttpMethod.DELETE, "/api/trainer-applications/me"))).toList();

    private final OwnerSandboxService sandbox;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        Authentication login = SecurityContextHolder.getContext().getAuthentication();
        // 로그인하지 않은 요청은 소유자의 것이 될 수 없다. 보통 요청처럼 뒤에서 401 로 끊는다.
        if (request.getHeader(HEADER) == null || login == null || CONTROL.matches(request)) {
            chain.doFilter(request, response);
            return;
        }

        SandboxPersona persona;
        SandboxPrincipal principal;
        try {
            String ownerId = sandbox.requireOwner(login);
            if (!allows(request)) {
                throw SandboxException.routeBlocked();
            }
            persona = persona(request);
            principal = sandbox.principal(ownerId, persona);
        } catch (SandboxException e) {
            SecurityContextHolder.clearContext();
            refuse(response, e);
            return;
        }

        actAs(principal, persona, response);
        chain.doFilter(request, response);
    }

    static boolean allows(HttpServletRequest request) {
        return ALLOWED.stream().anyMatch(route -> route.matches(request));
    }

    /** 이 요청의 로그인을 합성 계정으로 바꾸고 응답에 알린다. */
    static void actAs(SandboxPrincipal principal, SandboxPersona persona, HttpServletResponse response) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(context);
        response.setHeader(HEADER, persona.name());
    }

    /** JwtFilter 는 비동기 재디스패치에서도 소유자 로그인을 다시 넣으므로 이 필터도 다시 실행해야 한다. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    /** 정확히 하나의 값이 이름과 글자 그대로 같아야 한다. */
    private static SandboxPersona persona(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders(HEADER));
        return Arrays.stream(SandboxPersona.values())
            .filter(persona -> values.equals(List.of(persona.name())))
            .findFirst().orElseThrow(SandboxException::invalidHeader);
    }

    /** 코드와 문구는 SandboxException 의 상수뿐이라 이스케이프할 글자가 없다. */
    static void refuse(HttpServletResponse response, SandboxException e) throws IOException {
        response.setStatus(e.getStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"status\":" + e.getStatus().value() + ",\"error\":\"" + e.getStatus().name()
            + "\",\"code\":\"" + e.getCode() + "\",\"message\":\"" + e.getMessage() + "\"}");
    }
}
