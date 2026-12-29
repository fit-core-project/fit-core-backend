package com.fitcore.api.domain.trainer.invitation;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 새로 가입한 사용자가 가져온 초대를 쓴다. 가입 쪽이 이름(signupInvitation)이나 타입으로 주입받는다.
 * 빈은 항상 있지만 fit.trainer.enabled 가 꺼져 있으면 유효한 초대는 하나도 없다.
 */
@Component("signupInvitation")
@RequiredArgsConstructor
public class SignupInvitation {
    private final ObjectProvider<InvitationService> invitations;
    private final EntityManager entityManager;

    /**
     * 가입과 같은 트랜잭션에서 새 계정마다 한 번 호출한다. 트랜잭션이 없으면 실행하지 않는다. 예외가 나면 그 트랜잭션은
     * 커밋할 수 없으므로 계정이 만들어지지 않고 코드도 쓰지 않은 상태로 남는다.
     *
     * @throws InvitationException 쓸 수 없는 코드일 때
     * @throws com.fitcore.api.domain.trainer.membership.MembershipException 트레이너의 정원에 자리가 없을 때
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void claim(String code, String userId) {
        InvitationService service = invitations.getIfAvailable();
        if (service == null) {
            throw InvitationException.invalid();
        }
        entityManager.flush(); // 새 사용자 행이 아직 INSERT 전일 수 있다.
        service.claimAtSignup(code, userId);
    }
}
