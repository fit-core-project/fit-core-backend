package com.fitcore.api.global.auth.session;

import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.auth.proof.LoginProofFilter;
import com.fitcore.api.global.common.response.ErrorResponse;

/**
 * 프론트 서버(BFF)만 부르는 로그인 세션 API. 계약은 session-contract.md 에 있다.
 * 갱신 값은 쿠키로만 주고받는다. 본문에 넣으면 BFF 가 그대로 브라우저 스크립트에 넘길 수 있다.
 */
@RestController
@RequestMapping("/api/v1/auth/session")
public class LoginSessionController {
    static final String COOKIE = "__Host-fitcore_session";

    private final LoginSessionService sessions;
    private final String trustedOrigin;

    public LoginSessionController(
        LoginSessionService sessions, @Value("${app.frontend-url:http://localhost:3000}") String frontendUrl) {
        this.sessions = sessions;
        URI frontend = URI.create(frontendUrl.strip());
        this.trustedOrigin = (frontend.getScheme() + "://" + frontend.getAuthority()).toLowerCase(Locale.ROOT);
    }

    /** @param expiresIn 초 단위 */
    public record AccessResponse(String accessToken, long expiresIn, Instant sessionExpiresAt) {
    }

    /** 유효한 로그인 토큰이 있어도 LoginProofFilter 가 일회용 코드를 확인한 요청이 아니면 거부한다. */
    @PostMapping("/exchange")
    public ResponseEntity<AccessResponse> exchange(HttpServletRequest request, Authentication authentication,
        @CookieValue(name = COOKIE, required = false) String credential) {
        if (!LoginProofFilter.isProven(request)) {
            throw LoginSessionException.proofInvalid();
        }
        requireTrustedOrigin(request);
        return issued(sessions.exchange(authentication, credential));
    }

    @PostMapping("/refresh")
    public ResponseEntity<AccessResponse> refresh(
        HttpServletRequest request, @CookieValue(name = COOKIE, required = false) String credential) {
        requireTrustedOrigin(request);
        return issued(sessions.refresh(credential).orElseThrow(LoginSessionException::sessionInvalid));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
        HttpServletRequest request, @CookieValue(name = COOKIE, required = false) String credential) {
        requireTrustedOrigin(request);
        sessions.logout(credential);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    @ExceptionHandler(LoginSessionException.class)
    public ResponseEntity<ErrorResponse> handleRejected(LoginSessionException e) {
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    /** 토큰을 확인한 직후에 정지·탈퇴·연결 해제된 로그인. 세션은 만들지 않는다. */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ErrorResponse> handleEndedLogin() {
        return handleRejected(LoginSessionException.proofInvalid());
    }

    /** 잠그지 못했으면 바뀐 것이 없다. 로그아웃으로 보이면 안 된다. */
    @ExceptionHandler(ConcurrencyFailureException.class)
    public ResponseEntity<ErrorResponse> handleLockFailure() {
        return handleRejected(LoginSessionException.busy());
    }

    /** BFF 가 브라우저의 Origin 을 그대로 넘긴다. 로그인 결과를 돌려보내는 프론트 주소와 같아야 한다. */
    private void requireTrustedOrigin(HttpServletRequest request) {
        if (!Collections.list(request.getHeaders(HttpHeaders.ORIGIN)).equals(List.of(trustedOrigin))) {
            throw LoginSessionException.originNotAllowed();
        }
    }

    private static ResponseEntity<AccessResponse> issued(LoginSessionService.Issued issued) {
        Instant now = Instant.now();
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, cookie(issued.credential(), Duration.between(now, issued.expiresAt())))
            .body(new AccessResponse(issued.access().value(), issued.access().validFor().toSeconds(), issued.expiresAt()));
    }

    /** __Host- 는 Secure, Path=/, Domain 없음을 브라우저가 강제한다. BFF 가 그대로 전달해 프론트 주소의 쿠키가 된다. */
    private static String cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE, value)
            .path("/").maxAge(maxAge).secure(true).httpOnly(true).sameSite("Lax").build().toString();
    }
}
