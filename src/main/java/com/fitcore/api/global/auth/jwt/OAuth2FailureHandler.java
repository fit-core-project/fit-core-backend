package com.fitcore.api.global.auth.jwt;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;

import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;

/** 소유자 계정 통합 확인이 실패하면 프론트로 돌려보낸다. 일반 로그인 실패는 Spring Security 기본 동작 그대로다. */
public class OAuth2FailureHandler extends SimpleUrlAuthenticationFailureHandler {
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
        super.onAuthenticationFailure(request, response, exception);
    }
}
