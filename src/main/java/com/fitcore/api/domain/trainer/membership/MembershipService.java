package com.fitcore.api.domain.trainer.membership;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.TrainerShareCleanup;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 참여 코드 → 회원 신청 → 트레이너 승인. 트레이너-회원 연결은 {@link #approve} 에서만 새로 만든다.
 * 승인해도 회원 기록은 공유되지 않는다.
 *
 * <p>쓰기는 READ_COMMITTED 를 쓴다. 행 잠금을 기다린 뒤에는 앞 요청이 커밋한 내용을 봐야 하는데,
 * MariaDB 기본값인 REPEATABLE READ 에서는 보이지 않는다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class MembershipService {
    private static final long CODE_HOURS = 24;

    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final TrainerMemberships memberships;
    private final TrainerConsent consent;
    private final TrainerShareCleanup shareCleanup;
    private final MembershipRateLimiter rateLimiter;
    private final MembershipStore store;
    private final TrainerLinkRepository linkRepository;

    // ---- 트레이너 ----

    public Capacity capacity() {
        return memberships.capacity(currentTrainer());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MembershipCodeResponse issueCode() {
        String trainerId = currentTrainer();
        rateLimiter.acquire(MembershipRateLimiter.Action.ISSUE, trainerId);
        store.lockActiveRole(trainerId);
        long epoch = trainerAccess.epoch(trainerId);
        trainerAccess.requireTrainer(trainerId);

        String code = MembershipCodes.generate();
        LocalDateTime expiresAt = utcNow().plusHours(CODE_HOURS);
        store.replaceCode(trainerId, new MembershipStore.Code(MembershipCodes.hash(code), epoch, expiresAt));
        return new MembershipCodeResponse(code, expiresAt.toInstant(ZoneOffset.UTC));
    }

    /** 여러 번 호출해도 된다. 이미 이 코드로 들어온 신청은 그대로 남는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeCode() {
        String trainerId = currentTrainer();
        store.lockActiveRole(trainerId);
        store.deleteCode(trainerId);
    }

    public List<Membership> members() {
        String trainerId = currentTrainer();
        return store.listByTrainer(trainerId).stream().map(row -> view(row, trainerId)).toList();
    }

    /**
     * 정원 안에서 신청을 승인하고 연결을 만든다. 정원 행을 잠그므로 마지막 한 자리를 두고 동시에 승인해도 하나만 된다.
     * 이미 활성인 신청을 다시 승인하면 정원과 관계없이 같은 결과를 돌려준다.
     *
     * <p>회원의 트레이너는 한 명이다. 회원 계정을 잠그므로 두 트레이너가 동시에 승인해도 하나만 된다. 다른 트레이너가 있으면
     * 회원이 바로 그 연결을 끝내도 된다고 승인한 때에만, 예전 연결을 끝내고 새 연결을 만드는 일을 한 트랜잭션에서 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Membership approve(String applicationId) {
        String trainerId = currentTrainer();
        String memberId = ownedByTrainer(applicationId, trainerId).memberId();
        store.lockAccounts(trainerId, memberId);
        trainerAccess.requireTrainer(trainerId);
        Optional<Integer> maxMembers = store.lockMaxMembers(trainerId);
        MembershipStore.Row application = store.lock(applicationId).orElseThrow(MembershipService::notFound);

        if (application.status() == MembershipStatus.ACTIVE) {
            return view(application, trainerId);
        }
        if (application.status() == MembershipStatus.PAUSED) {
            throw MembershipException.relationshipPaused();
        }
        if (application.status() != MembershipStatus.PENDING) {
            throw MembershipException.invalidState();
        }
        List<MembershipStore.Connection> replaced = store.otherTrainers(trainerId, memberId);
        if (!replaced.isEmpty() && !transferApproved(application, replaced)) {
            throw MembershipException.memberHasTrainer();
        }
        memberships.requireSeat(trainerId, maxMembers);

        replaced.forEach(previous -> store.endLink(previous.linkId()));
        LocalDateTime now = utcNow();
        store.activate(applicationId, openLink(application, now).getId(), now);
        return view(store.find(applicationId).orElseThrow(MembershipService::notFound), trainerId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Membership reject(String applicationId) {
        String trainerId = currentTrainer();
        ownedByTrainer(applicationId, trainerId);
        MembershipStore.Row application = store.lock(applicationId).orElseThrow(MembershipService::notFound);
        if (application.status() == MembershipStatus.PENDING) {
            store.close(applicationId, MembershipStatus.REJECTED, utcNow());
            return view(store.find(applicationId).orElseThrow(MembershipService::notFound), trainerId);
        }
        if (application.status() != MembershipStatus.REJECTED) {
            throw MembershipException.invalidState();
        }
        return view(application, trainerId);
    }

    // ---- 회원 ----

    /**
     * 코드를 한 번 쓰고 승인 대기 신청을 만든다. 같은 회원이 같은 코드로 다시 요청하면 그 신청이 열려 있는 동안 같은
     * 신청을 돌려준다. 이미 열린 신청이 있으면 새 코드를 쓰지 않고 그 신청을 돌려준다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Membership apply(MembershipApplyRequest request) {
        String memberId = currentMember();
        rateLimiter.acquire(MembershipRateLimiter.Action.APPLY, memberId);
        String codeHash = MembershipCodes.hash(request.code());
        String trainerId = store.trainerOfCode(codeHash, memberId).orElseThrow(MembershipService::notFound);

        store.lockAccounts(trainerId, memberId);
        long memberEpoch = trainerAccess.epoch(memberId);
        trainerAccess.requireMember(memberId);
        if (!consent.serviceAllowed(memberId)) {
            throw MembershipException.serviceConsentRequired();
        }
        Optional<MembershipStore.Row> unclosed = store.lockUnclosed(trainerId, memberId);
        Optional<MembershipStore.Row> open = unclosed.filter(row -> row.status().open());
        if (open.isPresent() && codeHash.equals(open.get().codeHash())) {
            return view(open.get(), memberId);
        }

        LocalDateTime now = utcNow();
        // 없는 코드, 만료, 교체, 철회, 남이 쓴 코드를 모두 같은 404 로 답한다.
        MembershipStore.Code code = store.lockCode(trainerId)
            .filter(found -> found.hash().equals(codeHash) && now.isBefore(found.expiresAt())
                && trainerAccess.activeTrainer(trainerId) && trainerAccess.sameEpoch(trainerId, found.trainerEpoch()))
            .orElseThrow(MembershipService::notFound);
        if (open.isPresent()) {
            return view(open.get(), memberId);
        }

        unclosed.ifPresent(ended -> store.close(ended.applicationId(), ended.status(), now));
        store.deleteCode(trainerId);
        String applicationId = UUID.randomUUID().toString();
        store.insertPending(applicationId, trainerId, memberId, code.trainerEpoch(), memberEpoch, codeHash, now);
        return view(store.find(applicationId).orElseThrow(MembershipService::notFound), memberId);
    }

    public List<Membership> applications() {
        String memberId = currentMember();
        return store.listByMember(memberId).stream().map(row -> view(row, memberId)).toList();
    }

    /** 대기 중인 신청만 취소한다. 이미 취소된 신청은 그대로 성공한다. 활성 연결은 연결 해제 API 로 끊는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void cancel(String applicationId) {
        String memberId = currentMember();
        store.find(applicationId).filter(row -> row.memberId().equals(memberId))
            .orElseThrow(MembershipService::notFound);
        MembershipStore.Row application = store.lock(applicationId).orElseThrow(MembershipService::notFound);
        if (application.status() == MembershipStatus.PENDING) {
            store.close(applicationId, MembershipStatus.CANCELED, utcNow());
        } else if (application.status() != MembershipStatus.CANCELED) {
            throw MembershipException.invalidState();
        }
    }

    // ----

    /** 회원이 승인한 연결 하나뿐일 때만. 그 사이 다른 트레이너로 바뀌었거나 여럿이면 승인한 적이 없는 것과 같다. */
    private static boolean transferApproved(MembershipStore.Row application, List<MembershipStore.Connection> others) {
        return others.size() == 1 && others.getFirst().linkId().equals(application.transferLinkId());
    }

    /**
     * 승인 전부터 열려 있던 연결은 이어받지 않고 닫는다. 승인 없이 만들어졌거나 epoch 가 지난 연결이라, 재사용하면
     * 거기에 붙은 예전 공유 동의까지 되살아난다.
     */
    private TrainerLinkEntity openLink(MembershipStore.Row application, LocalDateTime now) {
        linkRepository.findOpenId(application.trainerId(), application.memberId())
            .flatMap(linkRepository::findForUpdateById)
            .filter(link -> link.getRevokedAt() == null)
            .ifPresent(previous -> {
                previous.revoke(utcNow());
                // Hibernate 는 INSERT 를 UPDATE 보다 먼저 보내므로 고유 키를 비우려면 먼저 반영해야 한다.
                linkRepository.saveAndFlush(previous);
                shareCleanup.endLink(previous.getId());
                store.cancelLessons(previous.getId());
            });
        return linkRepository.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(application.trainerId())
            .memberId(application.memberId())
            .trainerEpoch(application.trainerEpoch())
            .memberEpoch(application.memberEpoch())
            .createdAt(now)
            .build());
    }

    /** 신청한 회원이 나중에 트레이너가 되어도 자기 신청을 승인할 수 없도록 trainer_id 만 비교한다. */
    private MembershipStore.Row ownedByTrainer(String applicationId, String trainerId) {
        return store.find(applicationId).filter(row -> row.trainerId().equals(trainerId))
            .orElseThrow(MembershipService::notFound);
    }

    /**
     * 상대에게 보이는 프로필 정보는 앱 별칭뿐이다. 별칭은 저장해 둔 값이 아니라 지금 프로필의 값이므로, 거절·취소·해제·
     * 철회로 끝난 신청에서는 트레이너에게 회원의 별칭을 주지 않는다.
     */
    private static Membership view(MembershipStore.Row row, String viewerId) {
        boolean trainerView = row.trainerId().equals(viewerId);
        return new Membership(row.applicationId(), row.status(), trainerView ? memberAlias(row) : trainerAlias(row),
            row.status() == MembershipStatus.ACTIVE ? row.linkId() : null,
            row.createdAt().toInstant(ZoneOffset.UTC));
    }

    static String trainerAlias(MembershipStore.Row row) {
        return alias(row.trainerNickname(), "트레이너");
    }

    static String memberAlias(MembershipStore.Row row) {
        return alias(row.status().open() ? row.memberNickname() : null, "회원");
    }

    /** 제어 문자, 방향 전환 문자, 보이지 않는 문자로 이름을 속이지 못하게 한 줄로 정리한다. */
    private static String alias(String nickname, String neutral) {
        String alias = nickname == null ? "" : nickname.replaceAll("[\\p{C}\\s]+", " ").strip();
        return alias.isEmpty() ? neutral : alias;
    }

    private String currentTrainer() {
        String userId = currentUserId();
        trainerAccess.requireTrainer(userId);
        return userId;
    }

    private String currentMember() {
        String userId = currentUserId();
        trainerAccess.requireMember(userId);
        return userId;
    }

    private String currentUserId() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return userId;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }

    /** DATETIME 컬럼은 소수 초를 저장하지 않으므로 초 단위로 맞춘다. */
    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }
}
