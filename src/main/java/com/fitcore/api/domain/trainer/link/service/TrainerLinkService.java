package com.fitcore.api.domain.trainer.link.service;

import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.time.LocalDate;
import jakarta.persistence.EntityManager;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.routine.response.RoutineFinalResponse;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.link.entity.TrainerInviteEntity;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerInviteRepository;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.trainer.link.request.InviteAcceptRequest;
import com.fitcore.api.domain.trainer.link.request.InviteCreateRequest;
import com.fitcore.api.domain.trainer.link.request.InvitePreviewRequest;
import com.fitcore.api.domain.trainer.link.response.InviteAcceptResponse;
import com.fitcore.api.domain.trainer.link.response.InviteCreatedResponse;
import com.fitcore.api.domain.trainer.link.response.InvitePreviewResponse;
import com.fitcore.api.domain.trainer.link.response.InviteResponse;
import com.fitcore.api.domain.trainer.link.response.TrainerLinkResponse;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.trainer.share.TrainerShareCleanup;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * Trainer routine invitations and the member's links. Accepting shares the trainer's routine with the member and
 * nothing in the other direction. A code never connects anyone: the trainer must have approved the membership first,
 * and only that approval opens a link.
 *
 * <p>Writes use READ_COMMITTED: after waiting for a row lock they must see what the previous holder committed, which
 * MariaDB's default REPEATABLE READ snapshot would hide.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class TrainerLinkService {
    private static final long INVITE_HOURS = 24;
    private static final int ID_LENGTH = 36;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final EntityManager entityManager;
    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final TrainerLinks trainerLinks;
    private final TrainerMemberships memberships;
    private final TrainerShareCleanup shareCleanup;
    private final InviteRateLimiter rateLimiter;
    private final TrainerInviteRepository inviteRepository;
    private final TrainerLinkRepository linkRepository;
    private final RoutineDraftRepository routineDraftRepository;
    private final RoutineFinalRepository routineFinalRepository;
    private final UserRepository userRepository;

    @Transactional
    public InviteCreatedResponse createInvite(InviteCreateRequest request) {
        String trainerId = currentUserId();
        trainerAccess.requireTrainer(trainerId);
        rateLimiter.acquire(InviteRateLimiter.Action.ISSUE, trainerId);
        requireId(request.routineFinalId());

        FinalRoutinePayload payload = ownedRoutine(request.routineFinalId(), trainerId)
            .orElseThrow(() -> new BusinessException(ErrorCode.ROUTINE_NOT_FOUND));
        if (SharedRoutine.from(payload).isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }

        String code = InviteCodes.generate();
        LocalDateTime now = utcNow();
        TrainerInviteEntity invite = inviteRepository.save(TrainerInviteEntity.builder()
            .trainerId(trainerId)
            .trainerEpoch(trainerAccess.epoch(trainerId))
            .routineFinalId(request.routineFinalId())
            .codeHash(InviteCodes.hash(code))
            .createdAt(now)
            .expiresAt(now.plusHours(INVITE_HOURS))
            .build());
        return new InviteCreatedResponse(invite.getId(), code, toInstant(invite.getExpiresAt()));
    }

    /** The trainer's 100 most recent invites. */
    public List<InviteResponse> getInvites() {
        String trainerId = currentUserId();
        trainerAccess.requireTrainer(trainerId);
        long epoch = trainerAccess.epoch(trainerId);
        LocalDateTime now = utcNow();
        return inviteRepository.findTop100ByTrainerIdOrderByCreatedAtDesc(trainerId).stream()
            .map(invite -> new InviteResponse(invite.getId(), invite.getRoutineFinalId(),
                toInstant(invite.getExpiresAt()), invite.status(now, epoch)))
            .toList();
    }

    /** Repeating it is harmless. A used invite stays USED: cutting that connection is a separate request. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeInvite(String inviteId) {
        String trainerId = currentUserId();
        trainerAccess.requireTrainer(trainerId);
        TrainerInviteEntity invite = inviteRepository.findForUpdateByIdAndTrainerId(inviteId, trainerId)
            .orElseThrow(TrainerLinkService::notFound);
        if (invite.getUsedAt() == null && invite.getRevokedAt() == null) {
            invite.revoke(utcNow());
        }
    }

    public InvitePreviewResponse previewInvite(InvitePreviewRequest request) {
        String memberId = currentUserId();
        trainerAccess.requireMember(memberId);
        rateLimiter.acquire(InviteRateLimiter.Action.CODE, memberId);

        TrainerInviteEntity invite = inviteRepository.findByCodeHash(InviteCodes.hash(request.code()))
            .orElseThrow(TrainerLinkService::notFound);
        requireAcceptable(invite, memberId);
        requireApproved(linkRepository.findById(approvedLinkId(invite, memberId)), invite, memberId);
        SharedRoutine routine = sharedRoutine(invite);
        return new InvitePreviewResponse(invite.getId(), alias(invite.getTrainerId(), "트레이너"),
            toInstant(invite.getExpiresAt()), routine.blocks(), routine.totalEstimatedTime());
    }

    /**
     * Uses the invite once, on the approved link that already exists. A retry by the same member returns the copy
     * made the first time while that connection lasts; a cut connection is never reopened by any code.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InviteAcceptResponse acceptInvite(InviteAcceptRequest request) {
        String memberId = currentUserId();
        // Lock order is always member, invite, link. The member comes before anything reads the profile.
        if (inviteRepository.lockUser(memberId).isEmpty()) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        trainerAccess.requireMember(memberId);
        rateLimiter.acquire(InviteRateLimiter.Action.CODE, memberId);
        requireId(request.inviteId());
        if (!Boolean.TRUE.equals(request.confirmed())) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        String codeHash = InviteCodes.hash(request.code());

        TrainerInviteEntity invite = inviteRepository.findForUpdateByCodeHash(codeHash)
            .filter(found -> found.getId().equals(request.inviteId()))
            .orElseThrow(TrainerLinkService::notFound);
        requireAcceptable(invite, memberId);
        TrainerLinkEntity link = lockApprovedLink(invite, memberId);

        if (invite.getUsedAt() != null) {
            // The code belongs to the connection it was used on, not to a later one with the same trainer.
            if (!link.getId().equals(invite.getLinkId())) throw notFound();
            RoutineFinalEntity copy = routineFinalRepository.findById(invite.getCopiedFinalId())
                .filter(routine -> routine.getUserId().equals(memberId))
                .orElseThrow(TrainerLinkService::notFound);
            return new InviteAcceptResponse(invite.getLinkId(), RoutineFinalResponse.fromEntity(copy));
        }

        RoutineFinalEntity copy = saveCopy(sharedRoutine(invite), memberId);
        // Read back the database timestamp at its stored precision, just like an idempotent retry.
        routineFinalRepository.flush();
        entityManager.refresh(copy);
        invite.use(memberId, link.getId(), copy.getId(), utcNow());
        return new InviteAcceptResponse(link.getId(), RoutineFinalResponse.fromEntity(copy));
    }

    public List<TrainerLinkResponse> getLinks() {
        String userId = currentUserId();
        if (!trainerAccess.activeMember(userId) && !trainerAccess.activeTrainer(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return linkRepository.findAllById(trainerLinks.activeLinkIds(userId)).stream()
            .sorted(Comparator.comparing(TrainerLinkEntity::getCreatedAt).reversed()
                .thenComparing(TrainerLinkEntity::getId))
            .map(link -> new TrainerLinkResponse(link.getId(),
                link.getTrainerId().equals(userId)
                    ? alias(link.getMemberId(), "회원") : alias(link.getTrainerId(), "트레이너"),
                toInstant(link.getCreatedAt())))
            .toList();
    }

    /**
     * Either side may always cut its own link, even after losing its role or approval, so neither is checked here.
     * The shares and the unfinished PT appointments on it end in the same transaction.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void disconnect(String linkId) {
        String userId = currentUserId();
        // Consent changes lock the member's consent row first and then reach links and shares in either order, so
        // taking that row before the link keeps the two from deadlocking.
        linkRepository.findMemberIdForParty(linkId, userId).ifPresent(shareCleanup::lockConsent);
        TrainerLinkEntity link = linkRepository.findForUpdateById(linkId)
            .filter(found -> found.involves(userId))
            .orElseThrow(TrainerLinkService::notFound);
        if (link.getRevokedAt() == null) {
            link.revoke(utcNow());
            // The PT cancellation reads the stored time over JDBC.
            linkRepository.saveAndFlush(link);
        }
        shareCleanup.endLink(link.getId());
        memberships.cancelLessons(link.getId());
    }

    /** One 404 for every dead code, so an answer never tells whether it once existed or who used it. */
    private void requireAcceptable(TrainerInviteEntity invite, String memberId) {
        boolean acceptable = invite.getUsedAt() != null
            ? memberId.equals(invite.getMemberId()) && invite.getCopiedFinalId() != null
                && trainerLinks.active(invite.getLinkId())
            : invite.getRevokedAt() == null && utcNow().isBefore(invite.getExpiresAt())
                && !invite.getTrainerId().equals(memberId)
                && trainerAccess.activeTrainer(invite.getTrainerId())
                && trainerAccess.epoch(invite.getTrainerId()) == invite.getTrainerEpoch();
        if (!acceptable || trainerAccess.separatedBySandbox(invite.getTrainerId(), memberId)) throw notFound();
    }

    /** Holds the approved link until commit, so a disconnect happens either wholly before this accept or after it. */
    private TrainerLinkEntity lockApprovedLink(TrainerInviteEntity invite, String memberId) {
        Optional<TrainerLinkEntity> link = linkRepository.findForUpdateById(approvedLinkId(invite, memberId));
        // An earlier check may have loaded this row, and Hibernate would keep that state although the other side cut
        // the link while we waited for the lock.
        link.ifPresent(locked -> entityManager.refresh(locked));
        return requireApproved(link, invite, memberId);
    }

    private String approvedLinkId(TrainerInviteEntity invite, String memberId) {
        String linkId = memberships.requireApprovedLink(invite.getTrainerId(), memberId);
        if (linkId == null) throw accessDenied();
        return linkId;
    }

    /** A 403, unlike a dead code: the code is fine but this trainer has not approved this member. */
    private TrainerLinkEntity requireApproved(Optional<TrainerLinkEntity> link, TrainerInviteEntity invite,
                                              String memberId) {
        return link.filter(found -> found.getTrainerId().equals(invite.getTrainerId())
                && found.getMemberId().equals(memberId)
                && trainerLinks.active(found.getId()))
            .orElseThrow(TrainerLinkService::accessDenied);
    }

    private RoutineFinalEntity saveCopy(SharedRoutine routine, String memberId) {
        RoutineDraftEntity draft = routineDraftRepository.save(RoutineDraftEntity.builder()
            .userId(memberId)
            .generationStatus(GenerationStatus.success)
            .statusReasonCode(StatusReasonCode.none)
            .targetSplitLabel(SharedRoutine.SPLIT_LABEL)
            .isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest())
            .responsePayloadSnapshot(routine.toDraftSnapshot())
            .rationaleSummary(new ArrayList<>())
            .build());
        return routineFinalRepository.save(RoutineFinalEntity.builder()
            .routineDraft(draft)
            .userId(memberId)
            .targetWorkoutDate(LocalDate.now(KST))
            .targetSplitLabel(SharedRoutine.SPLIT_LABEL)
            .finalRoutinePayload(routine.toFinalPayload())
            .acceptedWithoutEdits(true)
            .userEditSummary(new ArrayList<>())
            .savedAt(LocalDateTime.now())
            .build());
    }

    private SharedRoutine sharedRoutine(TrainerInviteEntity invite) {
        return ownedRoutine(invite.getRoutineFinalId(), invite.getTrainerId())
            .flatMap(SharedRoutine::from)
            .orElseThrow(TrainerLinkService::notFound);
    }

    private Optional<FinalRoutinePayload> ownedRoutine(String routineFinalId, String ownerId) {
        return inviteRepository.findOwnedRoutine(routineFinalId, ownerId).stream()
            .findFirst()
            .map(row -> (FinalRoutinePayload) row[1]);
    }

    /** The nickname is the only profile field shown to the other side. */
    private String alias(String userId, String neutral) {
        return userRepository.findById(userId)
            .map(UserProfileEntity::getNickname)
            .map(SharedRoutine::cleanText)
            .filter(nickname -> !nickname.isEmpty())
            .orElse(neutral);
    }

    private String currentUserId() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return userId;
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank() || id.length() > ID_LENGTH) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }

    private static BusinessException accessDenied() {
        return new BusinessException(ErrorCode.ACCESS_DENIED);
    }

    /** Whole seconds, because DATETIME columns keep no fraction. */
    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    private static Instant toInstant(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC);
    }
}
