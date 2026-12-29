package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 트레이너 기능의 권한 판단. 요청이나 토큰에 적힌 역할은 보지 않고 호출할 때마다 DB 를 읽는다.
 *
 * <p>연결·초대·공유는 만들 때 양쪽의 epoch 를 저장하고, 매 요청 역할과 sameEpoch 를 함께 확인한다.
 * 정지·취소·복구마다 epoch 가 오르므로 한 번 어긋난 연결은 다시 유효해지지 않는다.
 * epoch 를 먼저 읽고 require 를 나중에 호출해야 그 사이의 변경이 안전한 쪽(무효)으로 처리된다.
 */
@Component
@RequiredArgsConstructor
public class TrainerAccess {
    /** 없거나 탈퇴한 사용자의 epoch. 저장하면 안 되는 값이며 sameEpoch 는 항상 false 를 준다. */
    public static final long NO_EPOCH = -1L;

    private final AccountAccessStore accounts;
    private final MasterIdentity masterIdentity;

    public void requireTrainer(String userId) {
        if (!activeTrainer(userId)) {
            throw AccountAccessException.denied();
        }
    }

    public void requireMember(String userId) {
        if (!activeMember(userId)) {
            throw AccountAccessException.denied();
        }
    }

    /** 현재 로그인한 본인이 소유자 관리자인지 확인한다. 로그인 문맥이 없거나 다른 사용자면 거부한다. */
    public void requireAdmin(String userId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (userId == null || !activeAdmin(authentication)
            || !(authentication.getPrincipal() instanceof PrincipalDetails details)
            || !userId.equals(details.getUser().getUserId())) {
            throw AccountAccessException.denied();
        }
    }

    public boolean activeTrainer(String userId) {
        return hasActiveRole(userId, AccountRole.TRAINER);
    }

    public boolean activeMember(String userId) {
        return hasActiveRole(userId, AccountRole.MEMBER);
    }

    /**
     * 설정된 소유자 소셜 계정으로 로그인한 관리자인지. 기존 ROLE_ADMIN 이나 account_role 값만으로는 통과하지 않는다.
     */
    public boolean activeAdmin(Authentication authentication) {
        if (!masterIdentity.configured() || authentication == null || !authentication.isAuthenticated()
            || !(authentication.getPrincipal() instanceof PrincipalDetails details)
            || details.getUser() == null || details.getSocialAccountId() == null) {
            return false;
        }
        String userId = details.getUser().getUserId();
        return hasActiveRole(userId, AccountRole.ADMIN)
            && masterIdentity.owners().stream()
                .filter(owner -> owner.allows(userId))
                .flatMap(owner -> accounts.findSocialIdentity(owner.provider(), owner.subject()).stream())
                .anyMatch(identity -> identity.userId().equals(userId)
                    && identity.socialAccountId().equals(details.getSocialAccountId()));
    }

    /** 역할이나 상태가 바뀔 때마다 증가한다. 없거나 탈퇴한 사용자는 NO_EPOCH. */
    public long epoch(String userId) {
        return userId == null ? NO_EPOCH : accounts.find(userId).map(AccountSnapshot::epoch).orElse(NO_EPOCH);
    }

    /**
     * 저장해 둔 epoch 가 아직 유효한지. 값을 직접 비교하면 탈퇴자의 -1 끼리 같아질 수 있으므로 이 메서드를 쓴다.
     * 없거나 탈퇴·정지된 사용자와 음수 값은 항상 false.
     */
    public boolean sameEpoch(String userId, long storedEpoch) {
        return userId != null && storedEpoch >= 0 && accounts.find(userId)
            .filter(account -> account.active() && account.epoch() == storedEpoch)
            .isPresent();
    }

    private boolean hasActiveRole(String userId, AccountRole role) {
        return userId != null && accounts.find(userId)
            .filter(account -> account.active() && account.role() == role)
            .isPresent();
    }
}
