package com.fitcore.api.infrastructure.oauth;

import jakarta.servlet.http.HttpSession;

import java.util.Optional;

/**
 * 소셜 계정 연동 모드의 세션 값. 한 번만 쓰이고 5분이 지나면 무시한다.
 * 남아 있는 연동 모드가 다음 사람의 로그인을 앞 사용자 계정에 붙이거나, 권한이 취소된 뒤 새 토큰을 만들지 못하게 한다.
 */
public final class OAuthLinkSession {
    /** 로그인 성공 처리에 연동 여부를 넘기는 요청 속성. */
    public static final String MODE_ATTRIBUTE = "oauth_mode";

    private static final String USER_ID = "link_user_id";
    private static final String EPOCH = "link_epoch";
    private static final String STARTED_AT = "link_started_at";
    private static final long VALID_MILLIS = 5 * 60 * 1000L;

    private OAuthLinkSession() {
    }

    public record Link(String userId, long epoch) {
    }

    public static void start(HttpSession session, String userId, long epoch) {
        session.setAttribute(USER_ID, userId);
        session.setAttribute(EPOCH, epoch);
        session.setAttribute(STARTED_AT, System.currentTimeMillis());
        session.setAttribute(MODE_ATTRIBUTE, "link");
    }

    /** 값을 읽으면서 모두 지운다. 연동 모드가 아니거나 만료됐으면 비어 있다. */
    public static Optional<Link> consume(HttpSession session) {
        if (session == null) {
            return Optional.empty();
        }
        Object mode = session.getAttribute(MODE_ATTRIBUTE);
        Object userId = session.getAttribute(USER_ID);
        Object epoch = session.getAttribute(EPOCH);
        Object startedAt = session.getAttribute(STARTED_AT);
        session.removeAttribute(MODE_ATTRIBUTE);
        session.removeAttribute(USER_ID);
        session.removeAttribute(EPOCH);
        session.removeAttribute(STARTED_AT);

        if ("link".equals(mode) && userId instanceof String id && epoch instanceof Long linkedEpoch
            && startedAt instanceof Long started && System.currentTimeMillis() - started <= VALID_MILLIS) {
            return Optional.of(new Link(id, linkedEpoch));
        }
        return Optional.empty();
    }
}
