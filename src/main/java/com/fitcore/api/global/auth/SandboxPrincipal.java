package com.fitcore.api.global.auth;

import lombok.Getter;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.fitcore.api.domain.user.entity.UserProfileEntity;

/**
 * 소유자가 샌드박스의 합성 계정으로 보낸 요청 하나의 로그인. SandboxFilter 만 만들고 토큰으로 바뀌지 않는다.
 *
 * <p>getUser() 는 합성 계정이라 기록과 역할 확인은 모두 그 계정을 따른다. 소셜 계정이 없으므로 관리자나 소유자 확인은
 * 통과하지 못한다. AI 사용량만 실제로 비용을 내는 소유자를 따른다.
 */
@Getter
public final class SandboxPrincipal extends PrincipalDetails {
    private final String ownerId;

    public SandboxPrincipal(UserProfileEntity persona, String ownerId) {
        super(persona);
        this.ownerId = ownerId;
    }

    /** 지금 요청이 샌드박스 계정으로 처리되고 있는지. */
    public static boolean active() {
        return current() != null;
    }

    /** AI 사용량과 한도를 적용할 계정. 샌드박스에서는 실제 소유자이고, 아니면 userId 그대로다. */
    public static String payer(String userId) {
        SandboxPrincipal sandbox = current();
        return sandbox == null ? userId : sandbox.ownerId;
    }

    private static SandboxPrincipal current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof SandboxPrincipal sandbox
            ? sandbox : null;
    }
}
