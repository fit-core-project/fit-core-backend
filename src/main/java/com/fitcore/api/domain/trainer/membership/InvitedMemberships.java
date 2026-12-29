package com.fitcore.api.domain.trainer.membership;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.TrainerShareCleanup;

/**
 * 초대(V39)로 시작한 신청과 연결. MembershipService 와 같은 표와 잠금 순서를 쓰므로 정원과 쌍마다 하나라는 규칙이 똑같이
 * 지켜진다. 두 계정의 역할과 초대가 유효한지는 부르는 쪽이 계정을 먼저 잠그고 확인해 둔다.
 */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class InvitedMemberships {
    /** AccountAdminService 가 트레이너로 바꿀 때 정하는 기본 정원과 같다. */
    private static final int DEFAULT_MAX_MEMBERS = 10;

    private final MembershipStore store;
    private final TrainerMemberships memberships;
    private final MembershipRateLimiter rateLimiter;
    private final TrainerAccess trainerAccess;
    private final TrainerConsent consent;
    private final PrivacyConsentService consents;
    private final TrainerLinkRepository links;
    private final TrainerShareCleanup shareCleanup;

    /** 지금 유효한 신청이나 연결. 일시 중지한 연결도 든다. */
    public record Open(String applicationId, MembershipStatus status) {
        public boolean pending() {
            return status == MembershipStatus.PENDING;
        }

        public boolean linked() {
            return status == MembershipStatus.ACTIVE;
        }

        /** 중지한 연결은 회원이 안내를 다시 확인하고 재개해야 한다 (RelationshipService.resume). 초대로 대신할 수 없다. */
        public void requireNotPaused() {
            if (status == MembershipStatus.PAUSED) {
                throw MembershipException.relationshipPaused();
            }
        }
    }

    /** 참여 코드 발급과 한도를 함께 쓴다. */
    public void limitIssue(String userId) {
        rateLimiter.acquire(MembershipRateLimiter.Action.ISSUE, userId);
    }

    /** 참여 코드 신청과 한도를 함께 쓴다. */
    public void limitClaim(String userId) {
        rateLimiter.acquire(MembershipRateLimiter.Action.APPLY, userId);
    }

    public Optional<Open> open(String trainerId, String memberId) {
        return store.lockUnclosed(trainerId, memberId).filter(row -> row.status().open())
            .map(row -> new Open(row.applicationId(), row.status()));
    }

    /**
     * 동의가 없으면 회원이 방금 화면에서 동의한 버전으로 기록한다. 동의를 대신 만들지 않으므로 버전이 없으면 거부한다.
     * 새 동의는 남은 연결을 모두 닫으므로 신청이나 연결보다 먼저 해야 한다.
     */
    public void requireConsent(String memberId, String version) {
        if (consent.serviceAllowed(memberId)) {
            return;
        }
        if (version == null) {
            throw MembershipException.serviceConsentRequired();
        }
        consents.grant(memberId, ConsentPurpose.SERVICE, version);
    }

    /** 승인 대기 신청을 만든다. 정원은 트레이너가 승인할 때 확인한다. */
    public String apply(String trainerId, String memberId) {
        LocalDateTime now = now();
        closeEnded(trainerId, memberId, now);
        return insertPending(trainerId, memberId, now);
    }

    /** 가입 전에 자리가 있는지 미리 본다. 자리를 잡아 두지는 않으며 연결할 때 다시 확인한다. */
    public void requireSeat(String trainerId) {
        memberships.requireSeat(trainerId, store.lockMaxMembers(trainerId));
    }

    /**
     * 초대가 곧 트레이너의 승인이다. 이미 낸 신청이 있으면 그 신청을 승인한다. READ_COMMITTED 여야 한다.
     *
     * <p>다른 트레이너가 있으면(중지한 연결도) 거부한다. 트레이너 변경은 회원이 신청하고 승인한 뒤
     * {@link MembershipService#approve} 로만 한다.
     */
    public String link(String trainerId, String memberId) {
        memberships.requireNoOtherTrainer(trainerId, memberId);
        requireSeat(trainerId);
        LocalDateTime now = now();
        Optional<MembershipStore.Row> pending = closeEnded(trainerId, memberId, now);
        if (pending.filter(row -> row.status() == MembershipStatus.PAUSED).isPresent()) {
            throw MembershipException.relationshipPaused();
        }
        if (!store.otherTrainers(trainerId, memberId).isEmpty()) {
            throw MembershipException.memberHasTrainer();
        }
        String applicationId = pending.map(MembershipStore.Row::applicationId)
            .orElseGet(() -> insertPending(trainerId, memberId, now));
        closePreviousLink(trainerId, memberId);
        String linkId = links.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(trainerId)
            .memberId(memberId)
            .trainerEpoch(trainerAccess.epoch(trainerId))
            .memberEpoch(trainerAccess.epoch(memberId))
            .createdAt(now)
            .build()).getId();
        store.activate(applicationId, linkId, now);
        if (!store.approved(linkId)) {
            throw new IllegalStateException("The invited member could not be connected.");
        }
        return applicationId;
    }

    /** 초대로 트레이너가 된 계정의 정원. 정한 적이 있으면 그대로 둔다. */
    public void openCapacity(String ownerId, String trainerId) {
        if (store.lockMaxMembers(trainerId).isEmpty()) {
            store.saveMaxMembers(trainerId, null, DEFAULT_MAX_MEMBERS, ownerId, now());
        }
    }

    /** 이미 무효가 된 신청을 닫아 자리를 비운다. 유효한 신청이면 그대로 돌려준다. */
    private Optional<MembershipStore.Row> closeEnded(String trainerId, String memberId, LocalDateTime now) {
        Optional<MembershipStore.Row> unclosed = store.lockUnclosed(trainerId, memberId);
        unclosed.filter(row -> !row.status().open())
            .ifPresent(ended -> store.close(ended.applicationId(), ended.status(), now));
        return unclosed.filter(row -> row.status().open());
    }

    private String insertPending(String trainerId, String memberId, LocalDateTime now) {
        String applicationId = UUID.randomUUID().toString();
        // 신청마다 다른 값이 필요하다. 아무도 보지 못하는 코드라 다시 쓸 수 없다.
        store.insertPending(applicationId, trainerId, memberId, trainerAccess.epoch(trainerId),
            trainerAccess.epoch(memberId), MembershipCodes.hash(MembershipCodes.generate()), now);
        return applicationId;
    }

    /** MembershipService.openLink 와 같다. 승인 전부터 열려 있던 연결은 이어받지 않고 닫는다. */
    private void closePreviousLink(String trainerId, String memberId) {
        links.findOpenId(trainerId, memberId)
            .flatMap(links::findForUpdateById)
            .filter(link -> link.getRevokedAt() == null)
            .ifPresent(previous -> {
                previous.revoke(now());
                links.saveAndFlush(previous);
                shareCleanup.endLink(previous.getId());
                store.cancelLessons(previous.getId());
            });
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }
}
