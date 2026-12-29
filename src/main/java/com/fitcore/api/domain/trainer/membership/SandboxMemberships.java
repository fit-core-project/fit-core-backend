package com.fitcore.api.domain.trainer.membership;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;

/** 소유자 샌드박스의 합성 트레이너와 합성 회원을 승인이 끝난 상태로 잇는다. OwnerSandboxService 만 쓴다. */
@Component
@RequiredArgsConstructor
public class SandboxMemberships {
    /** 역할을 트레이너로 바꿀 때 정하는 기본 정원이자 샌드박스의 회원 수와 같다. */
    private static final int CAPACITY = 10;

    private final MembershipStore store;
    private final TrainerAccess trainerAccess;
    private final TrainerLinkRepository links;

    /** 처음 상태의 정원을 정하고 잇는다. 회원들의 SERVICE 동의가 끝나 있어야 한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void connect(String ownerId, String trainerId, List<String> memberIds) {
        LocalDateTime now = now();
        store.saveMaxMembers(trainerId, store.lockMaxMembers(trainerId).orElse(null), CAPACITY, ownerId, now);
        link(trainerId, memberIds, now);
    }

    /**
     * 이미 쓰던 트레이너에게 새 회원만 더 잇는다. 정원과 원래 회원의 연결·신청·코드는 바꾸지 않는다.
     * 두 계정과 새 회원의 SERVICE 동의는 부르는 쪽이 먼저 잠그고 끝내 둔다.
     *
     * @return 정원이 처음 상태와 다르거나 새 회원이 다 들어갈 수 없으면 false. 이때는 아무것도 잇지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean extend(String trainerId, List<String> memberIds) {
        int capacity = store.lockMaxMembers(trainerId).orElse(0);
        if (capacity != CAPACITY || store.activeCount(trainerId) + memberIds.size() > capacity) {
            return false;
        }
        link(trainerId, memberIds, now());
        return true;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    /** 같은 샌드박스가 아니면 승인으로 인정되지 않아 전체를 되돌린다. */
    private void link(String trainerId, List<String> memberIds, LocalDateTime now) {
        long trainerEpoch = trainerAccess.epoch(trainerId);
        for (String memberId : memberIds) {
            if (!store.otherTrainers(trainerId, memberId).isEmpty()) {
                throw new IllegalStateException("A sandbox member already has a trainer.");
            }
            long memberEpoch = trainerAccess.epoch(memberId);
            String linkId = links.saveAndFlush(TrainerLinkEntity.builder()
                .trainerId(trainerId)
                .memberId(memberId)
                .trainerEpoch(trainerEpoch)
                .memberEpoch(memberEpoch)
                .createdAt(now)
                .build()).getId();
            String applicationId = UUID.randomUUID().toString();
            // 아무도 보지 못하는 코드라 다시 쓸 수 없다.
            store.insertPending(applicationId, trainerId, memberId, trainerEpoch, memberEpoch,
                MembershipCodes.hash(MembershipCodes.generate()), now);
            store.activate(applicationId, linkId, now);
            if (!store.approved(linkId)) {
                throw new IllegalStateException("Sandbox accounts could not be connected.");
            }
        }
    }
}
