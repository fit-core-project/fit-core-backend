package com.fitcore.api.infrastructure.oauth;

/**
 * 세션 연동 모드는 없어졌다. OAuth2SuccessHandler 가 아직 읽는 요청 속성 이름만 남아 있고 값을 넣는 곳은 없다.
 * 그 참조를 지울 때 이 클래스도 함께 지운다.
 */
public final class OAuthLinkSession {
    public static final String MODE_ATTRIBUTE = "oauth_mode";

    private OAuthLinkSession() {
    }
}
