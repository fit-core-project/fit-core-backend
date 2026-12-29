package com.fitcore.api.global.auth.jwt;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.proof.LoginProofStore;
import com.fitcore.api.infrastructure.oauth.OAuthLinkSession;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;

@Component
@RequiredArgsConstructor
public class OAuth2SuccessHandler extends SimpleUrlAuthenticationSuccessHandler {
    private final TokenProvider tokenProvider;
    private final LoginProofStore loginProofs;

    @Value("${app.frontend-url:http://localhost:3000}")
    private String frontendUrl;

    @Override
    public void onAuthenticationSuccess(
        HttpServletRequest request, HttpServletResponse response,
        Authentication authentication) throws IOException {

        // 소유자 계정 통합 확인은 토큰 없이 결과만 알린다.
        if (authentication.getPrincipal() instanceof OwnerLinkSession.Proof) {
            getRedirectStrategy().sendRedirect(request, response, frontendUrl + "/my?ownerLink=verified");
            return;
        }

        // 연동 모드는 CustomOAuth2UserService 가 세션에서 꺼내 지우고 요청 속성으로 넘긴다.
        String oauthMode = (String) request.getAttribute(OAuthLinkSession.MODE_ATTRIBUTE);

        // Principal 체크
        if (authentication.getPrincipal() == null) {
            throw new IOException("인증 정보를 찾을 수 없습니다.");
        }

        Object principal = authentication.getPrincipal();

        if (principal instanceof PrincipalDetails principalDetails) {
            if (principalDetails.getUser() != null) {
                String profileImageUrl = principalDetails.getUser().getProfileImageUrl();

                // 토큰은 주소에 싣지 않는다. 서버에 두고, 한 번만 쓰는 코드를 # 뒤에 실어 서버와 접근 로그에 남지 않게 한다.
                String code = loginProofs.issue(tokenProvider.createToken(authentication, profileImageUrl));

                UriComponentsBuilder builder =
                    UriComponentsBuilder.fromUriString(frontendUrl + "/oauth2/redirect").fragment("code=" + code);

                // mode가 존재하면 파라미터로 추가 (프론트엔드에서 신규/링크 구분 가능)
                if (oauthMode != null) {
                    builder.queryParam("mode", oauthMode);
                }

                // DefaultRedirectStrategy 는 이동할 주소를 DEBUG 로그에 남기므로 쓰지 않는다.
                response.sendRedirect(builder.build().toUriString());
            } else {
                throw new IOException("유저 정보를 찾을 수 없습니다.");
            }
        } else {
            throw new IOException("인증 객체가 PrincipalDetails 타입이 아닙니다.");
        }
    }
}
