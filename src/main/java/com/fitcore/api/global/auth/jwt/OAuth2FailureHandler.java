package com.fitcore.api.global.auth.jwt;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;

import com.fitcore.api.global.auth.email.SocialSignupSession;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;

/**
 * 소유자 계정 통합 확인과 초대 가입이 실패하면 프론트로 돌려보낸다. 사용자가 이유를 알아야 하는 거절도 프론트가 안내한다.
 * 나머지 일반 로그인 실패는 Spring Security 기본 동작 그대로다.
 */
public class OAuth2FailureHandler extends SimpleUrlAuthenticationFailureHandler {
    /** CustomOAuth2UserService 의 오류 코드. 대문자로 바꿔 그대로 알린다. 소셜 제공자가 보낸 값은 내보내지 않는다. */
    private static final Set<String> EXPLAINED = Set.of(
        "invitation_required", "invitation_invalid", "invitation_unavailable", "explicit_link_required");

    private final String frontendUrl;

    public OAuth2FailureHandler(String frontendUrl) {
        super("/login?error");
        this.frontendUrl = frontendUrl;
    }

    @Override
    public void onAuthenticationFailure(
        HttpServletRequest request, HttpServletResponse response, AuthenticationException exception)
        throws IOException, ServletException {
        if (OwnerLinkSession.active(request)) {
            getRedirectStrategy().sendRedirect(request, response, frontendUrl + "/my?ownerLink=failed");
            return;
        }
        String reason = exception instanceof OAuth2AuthenticationException oauth ? oauth.getError().getErrorCode() : "";
        if (EXPLAINED.contains(reason)) {
            sendReason(request, response, reason.toUpperCase(Locale.ROOT));
        } else if (SocialSignupSession.active(request)) {
            sendReason(request, response, "SOCIAL_SIGNUP_FAILED");
        } else {
            super.onAuthenticationFailure(request, response, exception);
        }
    }

    private void sendReason(HttpServletRequest request, HttpServletResponse response, String reason) throws IOException {
        getRedirectStrategy().sendRedirect(request, response, frontendUrl + "/oauth2/redirect?error=" + reason);
    }
}
