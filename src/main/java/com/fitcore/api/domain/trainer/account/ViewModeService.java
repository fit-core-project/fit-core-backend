package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.DelegationViews.Access;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;
import com.fitcore.api.domain.trainer.account.DelegationViews.Mfa;
import com.fitcore.api.domain.trainer.account.DelegationViews.ModeView;
import com.fitcore.api.domain.trainer.account.DelegationViews.ViewMode;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 어느 화면을 볼지 로그인마다 기억한다. 권한은 주지도 빼앗지도 않으며, 다른 API 는 이 값을 보지 않는다.
 * 역할도 바꾸지 않는다. 소유자는 ADMIN 인 채로 트레이너로도 일하므로(TrainerAccess) access 의 admin 과 trainer 가 모두 true 다.
 */
@Service
@RequiredArgsConstructor
public class ViewModeService {
    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final DelegationAccess delegation;
    private final DelegationStore store;

    @Transactional(readOnly = true)
    public ModeView view(Authentication authentication) {
        return view(authentication, requireLogin(authentication));
    }

    @Transactional
    public ModeView choose(Authentication authentication, ViewMode mode) {
        PrincipalDetails login = requireLogin(authentication);
        String loginKey = DelegationAccess.loginKey(login).orElseThrow(DelegationException::reauthRequired);
        ModeView current = view(authentication, login);
        if (!current.availableModes().contains(mode)) {
            boolean mfaMissing = mode == ViewMode.ADMIN && current.grants().contains(GrantType.OPERATOR)
                && !current.mfa().verified();
            throw mfaMissing ? DelegationException.mfaRequired() : DelegationException.modeNotAllowed();
        }
        store.saveViewMode(login.getUser().getUserId(), loginKey, mode, Instant.now());
        return view(authentication, login);
    }

    private ModeView view(Authentication authentication, PrincipalDetails login) {
        String userId = login.getUser().getUserId();
        AccountSnapshot account = accounts.find(userId).filter(AccountSnapshot::active)
            .orElseThrow(AccountAccessException::denied);
        boolean admin = trainerAccess.activeAdmin(authentication);
        boolean owner = trainerAccess.activeOwner(authentication);
        boolean trainer = owner || account.role() == AccountRole.TRAINER;
        // 근거 없는 ADMIN 은 /api/trainer/me 와 같이 회원으로 알린다.
        AccountRole role = admin ? AccountRole.ADMIN : trainer ? AccountRole.TRAINER : AccountRole.MEMBER;

        Set<GrantType> grants = delegation.liveGrants(userId);
        Optional<Instant> verifiedUntil = grants.isEmpty() ? Optional.empty() : delegation.mfaVerifiedUntil(login);
        boolean operator = grants.contains(GrantType.OPERATOR) && verifiedUntil.isPresent();
        boolean research = grants.contains(GrantType.RESEARCHER) && verifiedUntil.isPresent();

        ViewMode own = ViewMode.valueOf(role.name());
        ViewMode highest = operator ? ViewMode.ADMIN : own;
        ViewMode mode = DelegationAccess.loginKey(login).flatMap(key -> store.viewMode(userId, key))
            .filter(chosen -> chosen.compareTo(highest) <= 0).orElse(own);
        return new ModeView(mode,
            Arrays.stream(ViewMode.values()).filter(each -> each.compareTo(highest) <= 0).toList(),
            role, owner, grants,
            new Mfa(!grants.isEmpty(), verifiedUntil.isPresent(), verifiedUntil.orElse(null)),
            new Access(trainer, admin, operator, research));
    }

    private static PrincipalDetails requireLogin(Authentication authentication) {
        return DelegationAccess.login(authentication).orElseThrow(AccountAccessException::denied);
    }
}
