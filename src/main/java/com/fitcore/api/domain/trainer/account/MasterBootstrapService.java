package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;

/** 설정된 소유자 소셜 계정의 로그인에서만 ADMIN 을 부여한다. 설정이 꺼져 있으면 아무것도 하지 않는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class MasterBootstrapService {
    private final MasterIdentity masterIdentity;
    private final AccountAccessStore accounts;
    private final AccountAuditStore audit;
    private final TrainerApplicationStore applications;
    private final SocialAccountRepository socialAccountRepository;

    public boolean isMasterIdentity(String provider, String subject) {
        return masterIdentity.matches(provider, subject);
    }

    /**
     * 이메일이 같다는 이유로 새 소셜 계정을 기존 사용자에 붙여도 되는지.
     * 이메일은 본인 확인 수단이 아니므로 트레이너·관리자·심사 중인 계정과 소유자 식별자에는 허용하지 않는다.
     * 승인과 엇갈리지 않도록 사용자 행을 잠그고 현재 역할을 읽는다.
     */
    @Transactional
    public boolean mayLinkByEmail(String existingUserId, String provider, String subject) {
        if (masterIdentity.matches(provider, subject)
            || accounts.lock(existingUserId).filter(account -> account.role() == AccountRole.MEMBER).isEmpty()
            || applications.findLatest(existingUserId)
                .filter(application -> application.status() == TrainerApplicationStatus.PENDING).isPresent()) {
            return false;
        }
        return !masterIdentity.lists(existingUserId) && masterIdentity.owners().stream()
            .flatMap(owner -> accounts.findSocialIdentity(owner.provider(), owner.subject()).stream())
            .noneMatch(identity -> identity.userId().equals(existingUserId));
    }

    /**
     * 소셜 제공자가 확인한 일반 로그인(연동 모드 제외) 직후에 호출한다.
     * identities 설정이면 함께 적힌 다른 관리자는 잠그지도 내리지도 않으므로 동시에 로그인해도 서로를 내리지 않는다.
     */
    @Transactional
    public void onVerifiedLogin(SocialAccountEntity login) {
        String userId = login.getUser().getUserId();
        if (!masterIdentity.matches(login.getProvider(), login.getProviderId(), userId)) {
            return;
        }
        socialAccountRepository.flush(); // 첫 로그인이면 사용자 행이 아직 INSERT 전일 수 있다.
        AccountSnapshot before = accounts.lock(userId).orElseThrow(AccountAccessException::accountNotFound);
        boolean alreadyAdmin = before.role() == AccountRole.ADMIN;
        // identities 에서 빠진 관리자는 남은 관리자가 이미 ADMIN 이어도 다음 로그인 때 정리한다.
        if (!before.active() || (alreadyAdmin && !masterIdentity.userBound())) {
            return;
        }

        for (String otherId : accounts.findOtherAdminIds(userId)) {
            if (masterIdentity.lists(otherId)) {
                continue;
            }
            accounts.lock(otherId).filter(other -> other.role() == AccountRole.ADMIN).ifPresent(other -> {
                AccountSnapshot demoted = accounts.change(other, AccountRole.MEMBER, other.status(), true);
                audit.record(null, otherId, AccountAuditAction.MASTER_REPLACED, null,
                    other.state(), demoted.state(), demoted.epoch());
            });
        }
        if (alreadyAdmin) {
            return;
        }

        applications.deletePending(userId);
        AccountSnapshot after = accounts.change(before, AccountRole.ADMIN, before.status(), true);
        audit.record(null, userId, AccountAuditAction.MASTER_BOOTSTRAPPED, null,
            before.state(), after.state(), after.epoch());
        log.info("event=master_bootstrapped");
    }
}
