package com.fitcore.api.global.auth;

import lombok.Getter;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;

/**
 * 소유자가 샌드박스의 합성 계정으로 보낸 요청 하나의 로그인. SandboxFilter 와 SandboxTokenFilter 만 로그인으로 넣는다.
 *
 * <p>getUser() 는 합성 계정이라 기록과 역할 확인은 모두 그 계정을 따른다. 소셜 계정이 없으므로 관리자나 소유자 확인은
 * 통과하지 못한다. AI 요청 횟수도 합성 계정마다 따로 세지만, 소유자가 지금도 확인되면 본인 한도는 적용하지 않는다. 전체
 * 한도와 금액은 누가 쓰든 같다.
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

    /** 이 요청을 보낸 실제 사람의 계정. 샌드박스에서는 소유자이고, 아니면 userId 그대로다. AI 한도에는 쓰지 않는다. */
    public static String payer(String userId) {
        SandboxPrincipal sandbox = current();
        return sandbox == null ? userId : sandbox.ownerId;
    }

    /**
     * 이 소유자의 합성 트레이너로 만든 요청인지. 계정 행에 적힌 소유자와 종류를 보므로 다른 소유자의 계정이나 실제 계정으로는
     * 통과하지 못한다. 요청을 만들 때의 값이라, 지금도 유효한지는 TrainerAccess.outsideOwnSandbox 가 DB 로 확인한다.
     */
    public boolean ownedTrainer() {
        return ownerId != null && ownerId.equals(getUser().getSandboxOwnerId())
            && getUser().getSandboxPersona() == SandboxPersona.TRAINER;
    }

    /** 이 소유자의 합성 회원으로 만든 요청인지. ownedTrainer 처럼 요청을 만들 때의 값이다. */
    public boolean ownedMember() {
        SandboxPersona persona = getUser().getSandboxPersona();
        return ownerId != null && ownerId.equals(getUser().getSandboxOwnerId())
            && persona != null && persona != SandboxPersona.TRAINER;
    }

    /** 샌드박스 요청이 아니면 null. */
    public static SandboxPrincipal current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof SandboxPrincipal sandbox
            ? sandbox : null;
    }
}
