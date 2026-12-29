package com.fitcore.api.domain.trainer.link.service;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.routine.response.RoutineFinalResponse;
import com.fitcore.api.domain.trainer.link.repository.TrainerInviteRepository;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * Lets another module hand a trainer's routine to a member with the same privacy filter as an invite code
 * ({@link SharedRoutine}). It moves content only: who may send or receive it is for the caller to check first.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class RoutineHandover {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final TrainerInviteRepository inviteRepository;
    private final RoutineDraftRepository routineDraftRepository;
    private final RoutineFinalRepository routineFinalRepository;
    private final EntityManager entityManager;

    /**
     * The part of this owner's routine that may reach a member, as a new object.
     *
     * @throws BusinessException ROUTINE_NOT_FOUND when the owner has no such routine, INVALID_INPUT_VALUE when it cannot
     *                           be played as a whole
     */
    @Transactional(readOnly = true)
    public FinalRoutinePayload prepare(String routineFinalId, String ownerId) {
        FinalRoutinePayload original = inviteRepository.findOwnedRoutine(routineFinalId, ownerId).stream()
            .findFirst()
            .map(row -> (FinalRoutinePayload) row[1])
            .orElseThrow(() -> new BusinessException(ErrorCode.ROUTINE_NOT_FOUND));
        return shared(original).toFinalPayload();
    }

    /** Saves a new routine for the member, shaped like an accepted invite. Filters again, so nothing else can get in. */
    @Transactional(propagation = Propagation.MANDATORY)
    public RoutineFinalResponse save(FinalRoutinePayload sent, String memberId) {
        SharedRoutine routine = shared(sent);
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
        RoutineFinalEntity copy = routineFinalRepository.save(RoutineFinalEntity.builder()
            .routineDraft(draft)
            .userId(memberId)
            .targetWorkoutDate(LocalDate.now(KST))
            .targetSplitLabel(SharedRoutine.SPLIT_LABEL)
            .finalRoutinePayload(routine.toFinalPayload())
            .acceptedWithoutEdits(true)
            .userEditSummary(new ArrayList<>())
            .savedAt(LocalDateTime.now())
            .build());
        // Read back the database timestamp at its stored precision, just like an idempotent retry.
        routineFinalRepository.flush();
        entityManager.refresh(copy);
        return RoutineFinalResponse.fromEntity(copy);
    }

    /** Empty when the member no longer has it. */
    @Transactional(readOnly = true)
    public Optional<RoutineFinalResponse> find(String routineFinalId, String memberId) {
        return routineFinalRepository.findById(routineFinalId)
            .filter(routine -> routine.getUserId().equals(memberId))
            .map(RoutineFinalResponse::fromEntity);
    }

    private static SharedRoutine shared(FinalRoutinePayload source) {
        return SharedRoutine.from(source).orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT_VALUE));
    }
}
