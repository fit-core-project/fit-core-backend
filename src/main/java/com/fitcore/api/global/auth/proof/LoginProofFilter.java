package com.fitcore.api.global.auth.proof;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 로그인 세션을 만드는 요청은 소셜 로그인 직후 받은 일회용 코드로만 통과시킨다. 액세스 토큰만으로는 긴 세션을 만들 수 없다.
 *
 * <p>코드를 서버에 두었던 로그인 토큰으로 바꿔 넘기므로 뒤의 JwtFilter 는 평소처럼 인증한다. 그래서 Spring Security 전체보다
 * 먼저 실행한다. 경로는 컨트롤러와 같은 방식으로 비교한다. 문자열로 비교하면 %65xchange 같은 주소가 빠져나간다.
 */
@Component
@Order(SecurityFilterProperties.DEFAULT_FILTER_ORDER - 1)
public class LoginProofFilter extends OncePerRequestFilter {
    public static final String PATH = "/api/v1/auth/session/exchange";

    private static final PathPatternRequestMatcher EXCHANGE = PathPatternRequestMatcher.pathPattern(PATH);
    private static final String LOGIN_JWT = LoginProofFilter.class.getName() + ".LOGIN_JWT";
    private static final String BEARER = "Bearer ";

    private final LoginProofStore proofs;
    private final String trustedOrigin;

    public LoginProofFilter(
        LoginProofStore proofs, @Value("${app.frontend-url:http://localhost:3000}") String frontendUrl) {
        this.proofs = proofs;
        URI frontend = URI.create(frontendUrl.strip());
        this.trustedOrigin = (frontend.getScheme() + "://" + frontend.getAuthority()).toLowerCase(Locale.ROOT);
    }

    /** 이 요청이 일회용 코드로 통과했는지. 서버 안의 요청 속성이라 클라이언트가 만들 수 없다. */
    public static boolean isProven(HttpServletRequest request) {
        return request.getAttribute(LOGIN_JWT) != null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        // 오류 재디스패치. 원래 헤더에는 코드가 있어 다시 바꾸지 않으면 5xx 가 로그인 안 됨으로 바뀐다.
        if (request.getAttribute(LOGIN_JWT) instanceof String loginJwt) {
            chain.doFilter(new LoginRequest(request, loginJwt), response);
            return;
        }
        if (!EXCHANGE.matches(request) || CorsUtils.isPreFlightRequest(request)) {
            chain.doFilter(request, response);
            return;
        }

        String loginJwt;
        try {
            loginJwt = redeem(request);
        } catch (LoginProofException e) {
            refuse(response, e);
            return;
        }
        request.setAttribute(LOGIN_JWT, loginJwt);
        chain.doFilter(new LoginRequest(request, loginJwt), response);
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    /** 코드는 나머지를 모두 확인한 뒤에 소모한다. */
    private String redeem(HttpServletRequest request) throws IOException {
        if (!Collections.list(request.getHeaders(HttpHeaders.ORIGIN)).equals(List.of(trustedOrigin))) {
            throw LoginProofException.originNotAllowed();
        }
        List<String> credentials = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
        if (!HttpMethod.POST.matches(request.getMethod()) || request.getQueryString() != null
            || credentials.size() != 1 || !credentials.getFirst().startsWith(BEARER) || hasBody(request)) {
            throw LoginProofException.invalid();
        }
        return proofs.redeem(credentials.getFirst().substring(BEARER.length()));
    }

    /** 프록시가 빈 본문을 chunked 로 보낼 수 있어 길이를 모르면 읽어 본다. */
    private static boolean hasBody(HttpServletRequest request) throws IOException {
        return request.getContentLengthLong() > 0 || request.getInputStream().read() != -1;
    }

    /** 코드와 문구는 LoginProofException 의 상수뿐이라 이스케이프할 글자가 없다. */
    private static void refuse(HttpServletResponse response, LoginProofException e) throws IOException {
        response.setStatus(e.getStatus().value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"status\":" + e.getStatus().value() + ",\"error\":\"" + e.getStatus().name()
            + "\",\"code\":\"" + e.getCode() + "\",\"message\":\"" + e.getMessage() + "\"}");
    }

    /** Authorization 만 로그인 토큰으로 바꾼 요청. */
    private static final class LoginRequest extends HttpServletRequestWrapper {
        private final String authorization;

        private LoginRequest(HttpServletRequest request, String loginJwt) {
            super(request);
            this.authorization = BEARER + loginJwt;
        }

        @Override
        public String getHeader(String name) {
            return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? authorization : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)
                ? Collections.enumeration(List.of(authorization)) : super.getHeaders(name);
        }
    }
}
