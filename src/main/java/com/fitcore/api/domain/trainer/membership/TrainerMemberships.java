package com.fitcore.api.domain.trainer.membership;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 다른 모듈이 쓰는 승인·정원 경계. 빈은 항상 있지만 fit.trainer.enabled 가 꺼져 있으면 승인된 연결은 하나도 없다.
 *
 * <p>승인 여부는 호출할 때마다 DB 에서 다시 확인한다. 결과를 저장해 두고 쓰지 않는다.
 * 승인은 연결만 증명한다. 회원 기록을 읽어도 된다는 동의가 아니다.
 *
 * <p>TrainerLinks 가 이 클래스를 쓰므로 여기서 TrainerLinks 를 주입하면 안 된다.
 */
@Service
public class TrainerMemberships {
    private static final int MAX_CAPACITY = 10_000;

    private final MembershipStore store;
    private final TrainerAccess trainerAccess;
    private final TransactionTemplate committedRead;
    private final boolean enabled;

    public TrainerMemberships(MembershipStore store, TrainerAccess trainerAccess,
                              PlatformTransactionManager transactionManager,
                              @Value("${fit.trainer.enabled:false}") boolean enabled) {
        this.store = store;
        this.trainerAccess = trainerAccess;
        this.enabled = enabled;
        this.committedRead = new TransactionTemplate(transactionManager);
        this.committedRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.committedRead.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.committedRead.setReadOnly(true);
    }

    /**
     * 정원을 정하고 이력을 남긴다. 로그인한 소유자 관리자 본인만 할 수 있다. 호출한 쪽에 트랜잭션이 있으면 함께
     * 커밋되거나 취소된다. 트레이너 승인과 함께 쓸 때는 역할을 TRAINER 로 바꾼 <b>뒤에</b> 호출한다.
     *
     * <p>관리자 설정이므로 fit.trainer.enabled 와 관계없이 동작한다. 정원만으로는 아무 권한도 생기지 않는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void setCapacity(String actorId, String trainerId, int maxMembers) {
        trainerAccess.requireAdmin(actorId);
        if (maxMembers < 1 || maxMembers > MAX_CAPACITY) {
            throw MembershipException.invalidCapacity();
        }
        if (store.lockActiveRole(trainerId).filter(role -> role == AccountRole.TRAINER).isEmpty()) {
            throw MembershipException.notActiveTrainer();
        }
        Integer before = store.lockMaxMembers(trainerId).orElse(null);
        if (before != null && before == maxMembers) {
            return;
        }
        if (before != null && maxMembers < before && committedActiveCount(trainerId) > maxMembers) {
            throw MembershipException.capacityBelowActive();
        }
        store.saveMaxMembers(trainerId, before, maxMembers, actorId,
            LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS));
    }

    /** 숫자만 돌려주며 호출자의 권한은 확인하지 않는다. 관리자 또는 트레이너 본인인지는 호출하는 쪽이 확인한다. */
    @Transactional(readOnly = true)
    public Capacity capacity(String trainerId) {
        return Capacity.of(store.maxMembers(trainerId).orElse(null), store.activeCount(trainerId));
    }

    /** 정원 행을 잠근 뒤에 부른다. 중지한 회원은 자리를 차지하지 않으므로 새 승인과 재개가 모두 여기를 지나야 한다. */
    void requireSeat(String trainerId, Optional<Integer> lockedMaxMembers) {
        if (store.activeCount(trainerId) >= lockedMaxMembers.orElseThrow(MembershipException::capacityNotSet)) {
            throw MembershipException.capacityFull();
        }
    }

    /**
     * MembershipService 의 승인을 거치지 않고 연결을 만드는 모듈이 만들기 직전에 부른다. 두 계정을 커밋까지 잠그므로 그 사이
     * 다른 트레이너가 이 회원을 승인할 수 없다. 부르는 쪽 트랜잭션은 READ_COMMITTED 여야 한다. REPEATABLE READ 면 잠금을
     * 기다린 뒤에도 MariaDB 가 방금 커밋된 다른 연결을 보여 주지 않는다. 역할, 동의, 정원은 확인하지 않는다.
     *
     * @throws MembershipException 409 TRAINER_MEMBER_HAS_TRAINER. 일시 중지한 연결도 트레이너가 있는 것으로 본다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireNoOtherTrainer(String trainerId, String memberId) {
        store.lockAccounts(trainerId, memberId);
        if (!store.otherTrainers(trainerId, memberId).isEmpty()) {
            throw MembershipException.memberHasTrainer();
        }
    }

    /**
     * 연결을 끊은 모듈이 같은 트랜잭션에서 부른다. 끝나지 않은 PT 예약을 취소하며, 끊은 시각은 연결 행을 잠근 뒤에 정하고 DB 에
     * 이미 저장돼 있어야 한다. 부르는 쪽의 권한은 확인하지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelLessons(String linkId) {
        store.cancelLessons(linkId);
    }

    /** 이 연결이 트레이너의 승인으로 만들어졌고 양쪽 역할·상태·epoch 가 그대로이며 해제되거나 중지되지 않았는지 */
    @Transactional(readOnly = true)
    public boolean approved(String linkId) {
        return enabled && linkId != null && store.approved(linkId);
    }

    /**
     * 이 쌍의 승인된 연결 ID. 두 ID 중 하나가 현재 로그인한 본인인지는 호출하는 쪽이 확인한다.
     *
     * @throws BusinessException ACCESS_DENIED (403) 승인된 연결이 없거나 기능이 꺼져 있을 때
     */
    @Transactional(readOnly = true)
    public String requireApprovedLink(String trainerId, String memberId) {
        if (!enabled || trainerId == null || memberId == null) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return store.approvedLink(trainerId, memberId)
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_DENIED));
    }

    /** 이 회원을 승인한 트레이너. 중복 없이 항상 같은 순서로 돌려준다. */
    @Transactional(readOnly = true)
    public List<String> approvedTrainerIds(String memberId) {
        return enabled && memberId != null ? store.approvedTrainerIds(memberId) : List.of();
    }

    /**
     * 호출한 쪽 트랜잭션이 REPEATABLE READ (MariaDB 기본값)면 방금 커밋된 승인이 보이지 않는다. 정원 행을 잠근
     * 상태에서 별도 트랜잭션으로 읽으면 이미 끝난 승인은 모두 보이고 새 승인은 끼어들 수 없다.
     */
    private int committedActiveCount(String trainerId) {
        Integer count = committedRead.execute(status -> store.activeCount(trainerId));
        return count == null ? 0 : count;
    }
}
