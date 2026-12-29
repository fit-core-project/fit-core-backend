package com.fitcore.api.domain.trainer.paid;

import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.credit.CreditTariff;
import com.fitcore.api.domain.trainer.credit.TrainerCreditLedger;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;

/** 보통 계정의 호출을 어느 트레이너의 크레딧으로 낼지. 부를 때마다 DB 를 읽고, 바꾸는 일은 AiBudgetService 가 한다. */
@Component
@RequiredArgsConstructor
class PaidAiCredits {
    private final TrainerAccess access;
    private final TrainerMemberships memberships;
    private final TrainerCreditLedger ledger;
    /** V22 빈이 없어도 기동은 되고 유료 호출만 닫힌다. */
    private final ObjectProvider<AiBudgetService> budgets;

    /**
     * 활성 트레이너는 본인, 활성 회원은 지금 승인된 연결의 트레이너. 연결이 없거나 끝났으면 비어 있다. 여러 트레이너와
     * 연결됐으면 누구의 크레딧인지 서버가 고르지 않고 비워 둔다. 위임받은 관리자도 낼 사람이 없다.
     */
    Optional<String> trainerFor(String userId) {
        if (access.activeTrainer(userId)) {
            return Optional.of(userId);
        }
        List<String> trainers = access.activeMember(userId) ? memberships.approvedTrainerIds(userId) : List.of();
        return trainers.size() == 1 ? Optional.of(trainers.getFirst()) : Optional.empty();
    }

    /** 지금 잔액으로 이 경로를 한 번 부를 수 있는지. 보내기 전의 빠른 거절일 뿐이고 예약할 때 다시 확인한다. */
    boolean covers(String trainerId, PaidAiRoute route) {
        return ledger.available(trainerId) >= CreditTariff.price(route.costFeature().name());
    }

    /** 가장 싼 호출도 할 수 없는지 */
    boolean exhausted(String trainerId) {
        return ledger.available(trainerId) < CreditTariff.CHEAPEST;
    }

    /**
     * 트레이너 본인에게 보여 줄 잔액. 묶인 크레딧은 빠져 있고, 지급받은 적이 없으면 0 이다. 소유자이거나 합성 계정이면 비어 있다.
     *
     * @param trainerId trainerFor 가 활성 트레이너로 확인한 로그인 본인의 ID
     */
    Optional<Long> sharedAvailable(String trainerId) {
        if (access.outsideOwnSandbox(trainerId) || access.ownerTrainerId().filter(trainerId::equals).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(ledger.available(trainerId));
    }

    boolean requestUsed(String requestId) {
        return budgets.getObject().requestUsed(requestId);
    }
}
