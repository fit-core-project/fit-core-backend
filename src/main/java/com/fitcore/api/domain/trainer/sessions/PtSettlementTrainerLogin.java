package com.fitcore.api.domain.trainer.sessions;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 본인이 트레이너로 보낸 요청인지. 정산과 데스크가 함께 쓴다.
 *
 * <p>누가 트레이너인지는 TrainerAccess.activeTrainer 만 정한다. 다만 그 답은 상대방의 요청에서도 쓰여 이번 로그인을 보지 않는다.
 * 소유자는 ADMIN 인 채로 자기 회원의 트레이너를 겸하므로, ADMIN 계정이면 이번 로그인도 확인된 소유자의 것이어야 한다. 어느
 * 소셜 로그인인지 모르는 예전 토큰은 여기서 막힌다. 트레이너 계정의 로그인은 전과 같다.
 */
public final class PtSettlementTrainerLogin {
    private PtSettlementTrainerLogin() {
    }

    public static boolean active(TrainerAccess access, String userId) {
        Authentication login = SecurityContextHolder.getContext().getAuthentication();
        return login != null && login.getPrincipal() instanceof PrincipalDetails details
            && details.getUser().getUserId().equals(userId)
            && access.activeTrainer(userId)
            && (details.getUser().getAccountRole() != AccountRole.ADMIN || access.activeOwner(login));
    }
}
