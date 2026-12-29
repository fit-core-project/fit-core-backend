package com.fitcore.api.infrastructure.oauth.service;

import jakarta.servlet.http.HttpSession;

import org.springframework.context.support.GenericApplicationContext;

import com.fitcore.api.global.auth.email.SocialSignupSession;
import com.fitcore.api.global.auth.email.SocialSignups;
import com.fitcore.api.global.auth.invitation.SignupInvitations;

/**
 * 초대 규칙을 확인하지 않는 테스트에서 처음 로그인하는 사람을 초대받은 사람으로 만든다. 실제 티켓과 세션 표시를 거치고
 * 초대 모듈만 무엇이든 받아 주는 것으로 대신한다. 초대 규칙은 SocialSignupFlowTest 가 확인한다.
 */
final class InvitedLogin {
    private static final SocialSignups SIGNUPS = signups();

    private InvitedLogin() {
    }

    public static class AnyInvitation {
        public void claim(String code, String userId) {
        }
    }

    static void prepare(CustomOAuth2UserService service, String provider, HttpSession session) {
        service.setSocialSignups(SIGNUPS);
        String ticket = SIGNUPS.issue(provider, "synthetic");
        SocialSignupSession.start(session, SIGNUPS.open(ticket).orElseThrow().marker());
    }

    private static SocialSignups signups() {
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("signupInvitation", AnyInvitation.class);
        context.refresh();
        return new SocialSignups(new SignupInvitations(context));
    }
}
