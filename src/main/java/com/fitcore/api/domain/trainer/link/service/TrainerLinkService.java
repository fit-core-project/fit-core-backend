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
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * Trainer invitations and the links they create. Accepting shares the trainer's routine with the member and nothing
 * in the other direction.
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
        SharedRoutine routine = sharedRoutine(invite);
        return new InvitePreviewResponse(invite.getId(), alias(invite.getTrainerId(), "트레이너"),
            toInstant(invite.getExpiresAt()), routine.blocks(), routine.totalEstimatedTime());
    }

    /**
     * Uses the invite once. A retry by the same member returns the copy made the first time while that connection
     * lasts; a cut connection is never reopened by an old code.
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

        if (invite.getUsedAt() != null) {
            RoutineFinalEntity copy = routineFinalRepository.findById(invite.getCopiedFinalId())
                .filter(routine -> routine.getUserId().equals(memberId))
                .orElseThrow(TrainerLinkService::notFound);
            return new InviteAcceptResponse(invite.getLinkId(), RoutineFinalResponse.fromEntity(copy));
        }

        SharedRoutine routine = sharedRoutine(invite);
        LocalDateTime now = utcNow();
        TrainerLinkEntity link = openLink(invite, memberId, now);
        RoutineFinalEntity copy = saveCopy(routine, memberId);
        // Read back the database timestamp at its stored precision, just like an idempotent retry.
        routineFinalRepository.flush();
        entityManager.refresh(copy);
        invite.use(memberId, link.getId(), copy.getId(), now);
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

    /** Either side may always cut its own link, even after losing its role, so no role check here. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void disconnect(String linkId) {
        String userId = currentUserId();
        TrainerLinkEntity link = linkRepository.findForUpdateById(linkId)
            .filter(found -> found.involves(userId))
            .orElseThrow(TrainerLinkService::notFound);
        if (link.getRevokedAt() == null) {
            link.revoke(utcNow());
        }
    }

    /** One 404 for every reason, so an answer never tells whether a code exists or who used it. */
    private void requireAcceptable(TrainerInviteEntity invite, String memberId) {
        boolean acceptable = invite.getUsedAt() != null
            ? memberId.equals(invite.getMemberId()) && invite.getCopiedFinalId() != null
                && trainerLinks.active(invite.getLinkId())
            : invite.getRevokedAt() == null && utcNow().isBefore(invite.getExpiresAt())
                && !invite.getTrainerId().equals(memberId)
                && trainerAccess.activeTrainer(invite.getTrainerId())
                && trainerAccess.epoch(invite.getTrainerId()) == invite.getTrainerEpoch();
        if (!acceptable) throw notFound();
    }

    /** Reuses the pair's active link. One left over from an earlier epoch is closed and replaced, never revived. */
    private TrainerLinkEntity openLink(TrainerInviteEntity invite, String memberId, LocalDateTime now) {
        Optional<TrainerLinkEntity> existing = linkRepository
            .findForUpdateByTrainerIdAndMemberIdAndRevokedAtIsNull(invite.getTrainerId(), memberId);
        if (existing.isPresent()) {
            if (trainerLinks.active(existing.get().getId())) return existing.get();
            existing.get().revoke(now);
            // Hibernate runs inserts before updates; the unique key needs the old row closed first.
            linkRepository.saveAndFlush(existing.get());
        }
        return linkRepository.save(TrainerLinkEntity.builder()
            .trainerId(invite.getTrainerId())
            .memberId(memberId)
            .trainerEpoch(invite.getTrainerEpoch())
            .memberEpoch(trainerAccess.epoch(memberId))
            .createdAt(now)
            .build());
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

    /** Whole seconds, because DATETIME columns keep no fraction. */
    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    private static Instant toInstant(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC);
    }
}
