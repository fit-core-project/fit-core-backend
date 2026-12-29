package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.user.entity.SocialAccountEntity;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;

/** 설정된 카카오 계정의 가입·로그인에서 소유자에게 ADMIN 을 부여한다. 설정이 꺼져 있으면 아무것도 하지 않는다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class MasterBootstrapService {
    private final MasterIdentity masterIdentity;
    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final AccountAuditStore audit;
    private final TrainerApplicationStore applications;
    private final SocialAccountRepository socialAccountRepository;

    public boolean isMasterIdentity(String provider, String subject) {
        return masterIdentity.matches(provider, subject);
    }

    /**
     * 이메일이 같다는 이유로 새 소셜 계정을 기존 사용자에 붙여도 되는지.
     * 이메일은 본인 확인 수단이 아니므로 트레이너·관리자·심사 중인 계정과 소유자에게는 허용하지 않는다.
     * 승인과 엇갈리지 않도록 사용자 행을 잠그고 현재 역할을 읽는다.
     */
    @Transactional
    public boolean mayLinkByEmail(String existingUserId, String provider, String subject) {
        return !masterIdentity.matches(provider, subject)
            && accounts.lock(existingUserId).filter(account -> account.role() == AccountRole.MEMBER).isPresent()
            && applications.findLatest(existingUserId)
                .filter(application -> application.status() == TrainerApplicationStatus.PENDING).isEmpty()
            && !trainerAccess.ownsMasterIdentity(existingUserId);
    }

    /**
     * 소셜 제공자가 확인한 일반 로그인(연동 모드 제외) 직후에 호출한다.
     * 소유자가 로그인할 때마다 위임 근거가 없는 다른 ADMIN 을 내린다. 이 소유자가 위임한 관리자는 그대로 둔다.
     */
    @Transactional
    public void onVerifiedLogin(SocialAccountEntity login) {
        if (!masterIdentity.matches(login.getProvider(), login.getProviderId())) {
            return;
        }
        String userId = login.getUser().getUserId();
        socialAccountRepository.flush(); // 첫 로그인이면 사용자 행이 아직 INSERT 전일 수 있다.
        AccountSnapshot before = accounts.lock(userId).orElseThrow(AccountAccessException::accountNotFound);
        if (!before.active()) {
            return;
        }

        // 위임이 유효한지는 활성 ADMIN 인 소유자를 기준으로 판단하므로 소유자부터 정한다.
        if (before.role() != AccountRole.ADMIN) {
            applications.deletePending(userId);
            AccountSnapshot after = accounts.change(before, AccountRole.ADMIN, before.status(), true);
            audit.record(null, userId, AccountAuditAction.MASTER_BOOTSTRAPPED, null,
                before.state(), after.state(), after.epoch());
            log.info("event=master_bootstrapped");
        }

        for (String otherId : accounts.findOtherAdminIds(userId)) {
            AccountSnapshot other = accounts.find(otherId).orElse(null);
            if (other == null || trainerAccess.delegatedAdmin(other)) {
                continue;
            }
            // 확인하고 잠그는 사이에 바뀌었으면 방금 위임된 것일 수 있어 건드리지 않는다. 근거가 없으면 어차피 권한도 없다.
            accounts.lock(otherId).filter(other::equals).ifPresent(dormant -> {
                AccountSnapshot demoted = accounts.change(dormant, AccountRole.MEMBER, dormant.status(), true);
                audit.record(null, otherId, AccountAuditAction.MASTER_REPLACED, null,
                    dormant.state(), demoted.state(), demoted.epoch());
            });
        }
    }
}
