package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.membership.InvitedMemberships;

/** 소유자의 초대(V39)로 회원을 트레이너로 바꾼다. 결과는 소유자가 AccountAdminService.changeRole 로 지정한 것과 같다. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class InvitedTrainers {
    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final AccountAuditStore audit;
    private final InvitedMemberships memberships;

    /** 소유자의 카카오 계정을 가진 사용자인지. 아직 관리자로 로그인하지 않은 소유자도 해당한다. */
    public boolean owner(String userId) {
        return trainerAccess.ownsMasterIdentity(userId);
    }

    /**
     * 초대를 쓰는 요청에는 소유자의 로그인이 없다. 초대가 유효한지는 부르는 쪽이 확인하고, 여기서는 두 계정을 다시 본다.
     * 회원, 소유자 순서로 잠근다 (AccountAdminService.lockTarget 과 같다). 지금까지의 로그인, 동의, 연결은 모두 끝난다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void grant(String ownerId, String userId) {
        AccountSnapshot before = accounts.lock(userId)
            .filter(account -> account.active() && account.role() == AccountRole.MEMBER)
            .filter(account -> !owner(userId) && accounts.sandboxOwner(userId).isEmpty())
            .orElseThrow(AccountAccessException::denied);
        accounts.lock(ownerId)
            .filter(account -> account.active() && account.role() == AccountRole.ADMIN && owner(ownerId))
            .orElseThrow(AccountAccessException::denied);
        AccountSnapshot after = accounts.change(before, AccountRole.TRAINER, before.status(), true);
        audit.record(ownerId, userId, AccountAuditAction.TRAINER_GRANTED, null,
            before.state(), after.state(), after.epoch());
        memberships.openCapacity(ownerId, userId);
    }
}
