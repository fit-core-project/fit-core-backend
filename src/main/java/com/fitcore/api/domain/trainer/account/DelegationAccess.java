package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.DelegationStore.Grant;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxPrincipal;

/**
 * 개별 권한이 지금 유효한지. TrainerAccess 처럼 부를 때마다 DB 를 읽는다.
 *
 * <p>TrainerAccess 의 관리자·소유자 확인은 이 권한을 보지 않는다. 그래서 개별 권한으로는 기존 관리자 기능이 하나도 열리지 않고,
 * 이 권한을 직접 묻는 기능만 열린다.
 */
@Component
@RequiredArgsConstructor
class DelegationAccess {
    static final Duration MFA_VALID_FOR = Duration.ofHours(8);

    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final DelegationStore store;

    /** 지금 요청한 본인이 userId 이고, 그 권한이 유효하며, 이 로그인에서 MFA 를 확인했는지. 하나라도 모르면 false. */
    boolean allowed(String userId, GrantType type) {
        return userId != null && currentLogin()
            .filter(login -> userId.equals(login.getUser().getUserId()))
            .filter(login -> liveGrants(userId).contains(type))
            .flatMap(this::mfaVerifiedUntil)
            .isPresent();
    }

    /** MFA 와 상관없이 유효한 권한. */
    Set<GrantType> liveGrants(String userId) {
        EnumSet<GrantType> live = EnumSet.noneOf(GrantType.class);
        store.grantsOf(userId).stream().filter(this::live).map(Grant::grantType).forEach(live::add);
        return live;
    }

    /**
     * 지금의 소유자가 준 권한이고 그 뒤로 계정의 역할이나 상태가 바뀐 적이 없는지. 기존 ADMIN 위임과 같은 기준이라 한 번 끝난 권한은
     * 계정을 되돌려도 살아나지 않는다.
     */
    boolean live(Grant grant) {
        return trainerAccess.sameEpoch(grant.userId(), grant.epoch())
            && activeOwnerId().filter(grant.grantedBy()::equals).isPresent()
            && accounts.sandboxOwner(grant.userId()).isEmpty();
    }

    /** 지금 권한을 줄 수 있는 소유자. 확인할 수 없으면 비어 있고, 그동안 모든 개별 권한이 멈춘다. */
    Optional<String> activeOwnerId() {
        return trainerAccess.masterUserId()
            .filter(ownerId -> accounts.find(ownerId)
                .filter(owner -> owner.active() && owner.role() == AccountRole.ADMIN).isPresent());
    }

    /** 이 로그인의 MFA 확인이 끝나는 시각. 확인한 적이 없거나 지났으면 비어 있다. */
    Optional<Instant> mfaVerifiedUntil(PrincipalDetails login) {
        return loginKey(login)
            .flatMap(key -> store.mfaVerifiedAt(login.getUser().getUserId(), key))
            .map(verifiedAt -> verifiedAt.plus(MFA_VALID_FOR))
            .filter(Instant.now()::isBefore);
    }

    /** 어느 소셜 로그인인지까지 아는 토큰만 MFA 와 화면 모드를 붙일 수 있다. */
    static Optional<String> loginKey(PrincipalDetails login) {
        return Optional.ofNullable(login.getLoginKey()).filter(key -> login.getSocialAccountId() != null);
    }

    private static Optional<PrincipalDetails> currentLogin() {
        return login(SecurityContextHolder.getContext().getAuthentication());
    }

    /** 본인의 실제 로그인. 샌드박스의 합성 계정은 아니다. */
    static Optional<PrincipalDetails> login(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated()
            && authentication.getPrincipal() instanceof PrincipalDetails login
            && !(login instanceof SandboxPrincipal) && login.getUser() != null
            ? Optional.of(login) : Optional.empty();
    }
}
