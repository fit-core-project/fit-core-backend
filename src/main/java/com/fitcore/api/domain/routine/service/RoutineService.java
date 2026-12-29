package com.fitcore.api.domain.routine.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.exercise.entity.ExerciseTierEntity;
import com.fitcore.api.domain.exercise.repository.ExerciseTierRepository;
import com.fitcore.api.domain.routine.dto.Doms;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.util.MuscleMapper;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.trainer.paid.PaidAiException;
import com.fitcore.api.domain.trainer.privacy.AiFeature;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.domain.user.components.UserComponent;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.weight.recommend.WeightRecommendation;
import com.fitcore.api.domain.weight.recommend.WeightRecommendationService;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.domain.routine.request.RoutineFinalRequest;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.routine.response.RoutineDraftResponse;
import com.fitcore.api.domain.routine.response.RoutineFinalResponse;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import com.fitcore.api.infrastructure.ai.fallback.AiFailureClassifier;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RoutineService {
    private final RoutineDraftRepository routineDraftRepository;
    private final RoutineFinalRepository routineFinalRepository;
    private final SecurityUtils securityUtils;
    private final ObjectMapper objectMapper;
    private final AiClient aiClient;
    private final AiQualityHook quality;
    private final UserComponent userComponent;
    private final ExerciseTierRepository exerciseTierRepository;
    private final RoutineContextReader routineContexts;
    private final WeightRecommendationService weights;

    /** 중량을 다시 정한 루틴과 세트별 추천. 추천은 최근 기록을 담고 있어 저장이 끝난 뒤 응답에만 붙인다. */
    private record Generated(AiRoutineResponse routine, Map<Prescription, WeightRecommendation> recommendations) {
        void attachRecommendations() {
            recommendations.forEach(Prescription::setWeightRecommendation);
        }
    }

    // Do not hold a database connection while waiting for the model. Repository saves
    // run in their own transaction and a failed write must never trigger a second save.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RoutineDraftResponse generateRoutine(RoutineGenerateRequest request) {
        String userId = securityUtils.getCurrentUserId();
        boolean demo = JwtFilter.DEMO_USER_ID.equals(userId);
        var profile = demo ? Optional.<UserProfileEntity>empty() : userComponent.findById();
        AiRoutineRequest aiRequest = mapToAiRequest(request, demo ? null : userId, profile);
        Generated generated = requestRoutine(aiRequest, profile);
        AiRoutineResponse result = generated.routine();

        var draft = RoutineDraftEntity.builder()
            .userId(userId)
            .generationStatus(result.getGenerationStatus())
            .statusReasonCode(result.getStatusReasonCode())
            .targetSplitLabel(StringUtils.hasText(request.getTargetSplitLabel()) ? request.getTargetSplitLabel() : "custom")
            .isFallback(result.getIsFallback())
            .requestPayloadSnapshot(request)
            .responsePayloadSnapshot(result)
            .adapterRequestSnapshot(objectMapper.convertValue(aiRequest, new TypeReference<>() {}))
            .rationaleSummary(result.getRationaleSummary());

        // Demo finalization lives in the browser. Never share notes or history between visitors.
        if (demo) {
            return RoutineDraftResponse.fromEntity(draft.id(UUID.randomUUID().toString()).build());
        }
        RoutineDraftEntity saved = routineDraftRepository.save(draft.build());
        generated.attachRecommendations();
        return RoutineDraftResponse.fromEntity(saved);
    }

    /** Legacy adapter preview. The principal is the only source of private database context. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AiRoutineResponse previewRoutine(AiRoutineRequest request) {
        request.setUserId(securityUtils.getCurrentUserId());
        request.setPainAreas(request.getPainAreas().stream().map(area -> {
            String part = area.getOrDefault("area", area.getOrDefault("bodyPart", area.get("body_part")));
            if (!StringUtils.hasText(part)) throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
            Map<String, String> normalized = new HashMap<>(area);
            normalized.remove("area");
            normalized.remove("body_part");
            normalized.put("bodyPart", part);
            return normalized;
        }).toList());
        Generated generated = requestRoutine(request, userComponent.findById());
        generated.attachRecommendations();
        AiRoutineResponse result = generated.routine();
        if (!StringUtils.hasText(result.getRoutineDraftId())) result.setRoutineDraftId(UUID.randomUUID().toString());
        result.setTotalEstimatedTime(RoutineDraftResponse.resolveTotalEstimatedTime(result));
        return result;
    }

    private Generated requestRoutine(AiRoutineRequest aiRequest, Optional<UserProfileEntity> profile) {
        // Read before the try and before the call: a failed query must not become a fallback routine or use up
        // the caller's quota. The context is only sent; it never enters the snapshots or the response.
        RoutineContext context = null;
        if (!JwtFilter.DEMO_USER_ID.equals(securityUtils.getCurrentUserId())) {
            context = routineContexts.forCurrentUser();
            aiRequest.setUserId(context.actorId());
        }
        long started = System.nanoTime();
        AiRoutineResponse result = null;
        StatusReasonCode reason = StatusReasonCode.ai_schema_mismatch;
        try {
            result = aiClient.generateRoutine(aiRequest, context);
        } catch (PaidAiException e) {
            throw e; // 승인·한도 거부는 AI 장애가 아니므로 기본 루틴으로 바꾸지 않는다.
        } catch (RuntimeException e) {
            reason = AiFailureClassifier.classify(e);
        }

        Set<String> painAreas = new HashSet<>();
        aiRequest.getPainAreas().forEach(area -> painAreas.add(area.get("bodyPart").strip()));
        profile.map(UserProfileEntity::getPainAreas).ifPresent(areas -> areas.stream()
            .filter(Objects::nonNull).map(area -> area.getArea()).filter(StringUtils::hasText)
            .forEach(area -> painAreas.add(area.strip())));
        aiRequest.getDomsData().forEach((muscle, level) -> {
            if (level >= 3) painAreas.add(muscle);
        });
        painAreas.addAll(MuscleMapper.painTriggers(painAreas));
        Set<String> unavailable = Set.copyOf(aiRequest.getEquipment());
        if (!isUsable(result, painAreas, unavailable)) {
            log.warn("event=ai_fallback endpoint=generate-routine reason_category={}", reason);
            List<RoutineBlock> blocks = buildCatalogFallbackBlocks(aiRequest, painAreas, unavailable);
            result = createAiFailResponse(blocks, reason);
        }
        quality.recordCall(aiRequest.getUserId(), AiFeature.ROUTINE, result.getGenerationStatus(),
            result.getStatusReasonCode(), (System.nanoTime() - started) / 1_000_000);
        // 중량은 AI 가 아니라 서버가 정한다. 계산하지 못한 세트는 null 이고, 이미 받은 루틴은 버리지 않는다.
        return new Generated(result,
            weights.overrideWeights(result.getRoutineBlocks(), aiRequest.getReadinessLevel(), painAreas));
    }

    private boolean isUsable(AiRoutineResponse response, Set<String> painAreas, Set<String> unavailable) {
        if (response == null || response.getGenerationStatus() == null || response.getStatusReasonCode() == null
            || response.getIsFallback() == null || !StringUtils.hasText(response.getSummaryTitle())
            || response.getRationaleSummary() == null || response.getWarnings() == null
            || response.getRoutineBlocks() == null) {
            return false;
        }
        if (response.getGenerationStatus() == GenerationStatus.failed) {
            return !response.getIsFallback() && response.getRoutineBlocks().isEmpty()
                && response.getStatusReasonCode() == StatusReasonCode.emptyCandidate;
        }
        if ((response.getGenerationStatus() == GenerationStatus.fallback) != response.getIsFallback()
            || response.getRoutineBlocks().isEmpty() || response.getRationaleSummary().isEmpty()) {
            return false;
        }
        Set<Long> catalogIds = new HashSet<>();
        for (RoutineBlock block : response.getRoutineBlocks()) {
            if (block == null || block.getOrder() <= 0 || !StringUtils.hasText(block.getExerciseId())
                || !StringUtils.hasText(block.getExerciseName()) || block.getPrescription() == null
                || block.getPrescription().isEmpty() || containsAny(block.getEquipmentType(), unavailable)
                || (block.getPrimaryMuscles() != null && !block.getPrimaryMuscles().isEmpty()
                    && containsAny(block.getPrimaryMuscles().getFirst(), painAreas))) {
                return false;
            }
            if (!painAreas.isEmpty() || !unavailable.isEmpty()) {
                try {
                    catalogIds.add(Long.parseLong(block.getExerciseId()));
                } catch (NumberFormatException ignored) {
                    // Public golden examples also permit string exercise slugs.
                }
            }
            int index = 1;
            for (Prescription set : block.getPrescription()) {
                if (set == null || set.getSetIndex() != index++ || set.getTargetReps() <= 0
                    || set.getTargetRestSec() < 0 || set.getTargetRestSec() > 600
                    || set.getTargetRir() < 0 || set.getTargetRir() > 10
                    || (set.getTargetWeightKg() != null && (set.getTargetWeightKg().signum() < 0
                        || set.getTargetWeightKg().compareTo(BigDecimal.valueOf(500)) > 0))
                    || !StringUtils.hasText(set.getSetType())) {
                    return false;
                }
            }
        }
        return catalogIds.isEmpty() || exerciseTierRepository.findAllById(catalogIds).stream()
            .noneMatch(exercise -> conflicts(exercise, painAreas, unavailable));
    }

    private AiRoutineResponse createAiFailResponse(List<RoutineBlock> blocks, StatusReasonCode reasonCode) {
        AiRoutineResponse response = new AiRoutineResponse();
        response.setRoutineBlocks(blocks);

        if (blocks.isEmpty()) {
            response.setGenerationStatus(GenerationStatus.failed);
            response.setStatusReasonCode(StatusReasonCode.emptyCandidate);
            response.setIsFallback(false);
            response.setTotalEstimatedTime(0);
            response.setSummaryTitle("루틴을 만들 수 없음");
            response.setRationaleSummary(List.of("선택한 운동 부위, 통증, 근육통, 사용 불가 장비 조건을 모두 적용한 결과 사용 가능한 운동 후보가 없습니다."));
            response.setWarnings(List.of("운동 부위 또는 장비 조건을 변경한 뒤 다시 생성해 주세요."));
            log.warn("event=ai_fallback_empty_candidate reason_category={} fallback_used=false", reasonCode.name());
        } else {
            response.setGenerationStatus(GenerationStatus.fallback);
            response.setStatusReasonCode(reasonCode);
            response.setIsFallback(true);
            response.setTotalEstimatedTime(estimateFallbackTime(blocks));
            response.setSummaryTitle("기본 운동 루틴");
            response.setRationaleSummary(List.of(
                "AI 서버가 현재 닫혀 있어 기본 루틴으로 대체했습니다.",
                "통증이 있거나 컨디션이 좋지 않다면 강도를 낮춰 진행하세요."
            ));
            response.setWarnings(List.of("AI 서버 연결 실패로 개인화 정확도가 제한됩니다."));
        }

        return response;
    }

    private List<RoutineBlock> buildCatalogFallbackBlocks(AiRoutineRequest request,
                                                          Set<String> painAreas, Set<String> unavailableEquipment) {
        List<String> targetMuscles = resolveFallbackTargetMuscles(request);
        Set<String> seenNames = new HashSet<>();
        List<ExerciseTierEntity> selected = exerciseTierRepository.findAll().stream()
            .filter(ex -> isFallbackCandidate(ex, targetMuscles, painAreas, unavailableEquipment))
            .sorted(Comparator
                .comparingInt((ExerciseTierEntity ex) -> ex.getDifficultyTier() == null ? 99 : ex.getDifficultyTier().intValue())
                .thenComparing(ExerciseTierEntity::getId))
            .filter(ex -> seenNames.add(displayName(ex)))
            .limit(2)
            .toList();

        List<RoutineBlock> blocks = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            blocks.add(toRoutineBlock(toFallbackExercise(selected.get(i)), i + 1));
        }
        return blocks;
    }

    private List<String> resolveFallbackTargetMuscles(AiRoutineRequest request) {
        if (request.getTargetMuscles() != null && !request.getTargetMuscles().isEmpty()) {
            return normalizeTargetMuscles(request.getTargetMuscles());
        }
        String split = request.getTargetSplitLabel() == null ? "" : request.getTargetSplitLabel().trim().toLowerCase();
        return switch (split) {
            case "push" -> List.of("chest", "triceps", "front-deltoids");
            case "pull" -> List.of("upper-back", "biceps");
            case "legs" -> List.of("quadriceps", "gluteal");
            case "core" -> List.of("abs");
            default -> Collections.emptyList();
        };
    }

    private boolean isFallbackCandidate(
        ExerciseTierEntity exercise,
        List<String> targetMuscles,
        Set<String> painAreas,
        Set<String> unavailableEquipment
    ) {
        if (exercise.getPrimaryMuscle() == null || displayName(exercise) == null) {
            return false;
        }
        if (!targetMuscles.isEmpty() && !targetMuscles.contains(exercise.getPrimaryMuscle())) {
            return false;
        }
        return isBodyweight(exercise) && (exercise.getDifficultyTier() == null || exercise.getDifficultyTier() <= 3)
            && !conflicts(exercise, painAreas, unavailableEquipment);
    }

    private boolean conflicts(ExerciseTierEntity exercise, Set<String> painAreas, Set<String> unavailable) {
        return containsAny(exercise.getPrimaryMuscle(), painAreas)
            || containsAny(exercise.getSecondaryMuscle(), painAreas)
            || containsAny(exercise.getPainTriggers(), painAreas)
            || containsAny(exercise.getEquipmentReq(), unavailable);
    }

    private boolean containsAny(String csv, Set<String> values) {
        if (csv == null || csv.isBlank() || values.isEmpty()) {
            return false;
        }
        for (String token : csv.split(",")) {
            if (values.stream().anyMatch(value -> value.strip().equalsIgnoreCase(token.strip()))) {
                return true;
            }
        }
        return false;
    }

    private boolean isBodyweight(ExerciseTierEntity exercise) {
        return "BODYWEIGHT".equalsIgnoreCase(exercise.getEquipmentReq());
    }

    private FallbackExercise toFallbackExercise(ExerciseTierEntity exercise) {
        return new FallbackExercise(
            String.valueOf(exercise.getId()),
            displayName(exercise),
            null,
            collectMuscles(exercise),
            exercise.getEquipmentReq(),
            "STATIC".equalsIgnoreCase(exercise.getMovementType()) ? 3 : 2,
            "STATIC".equalsIgnoreCase(exercise.getMovementType()) ? 30 : 10,
            75
        );
    }

    /** User-facing exercise name: Korean catalog name (name_kr), then name_en. */
    private String displayName(ExerciseTierEntity exercise) {
        if (exercise.getNameKr() != null && !exercise.getNameKr().isBlank()) {
            return exercise.getNameKr().trim();
        }
        if (exercise.getNameEn() != null && !exercise.getNameEn().isBlank()) {
            return exercise.getNameEn().trim();
        }
        return null;
    }

    private List<String> collectMuscles(ExerciseTierEntity exercise) {
        List<String> muscles = new ArrayList<>();
        muscles.add(exercise.getPrimaryMuscle());
        if (exercise.getSecondaryMuscle() != null && !exercise.getSecondaryMuscle().isBlank()) {
            for (String secondary : exercise.getSecondaryMuscle().split(",")) {
                String muscle = secondary.trim();
                if (!muscle.isBlank() && !muscles.contains(muscle)) {
                    muscles.add(muscle);
                }
            }
        }
        return muscles;
    }

    private RoutineBlock toRoutineBlock(FallbackExercise exercise, int order) {
        RoutineBlock block = new RoutineBlock();
        block.setOrder(order);
        block.setExerciseId(exercise.exerciseId());
        block.setExerciseName(exercise.exerciseName());
        block.setMovementPattern(exercise.movementPattern());
        block.setPrimaryMuscles(exercise.primaryMuscles());
        block.setEquipmentType(exercise.equipmentType());
        block.setDefaultRestSec(exercise.restSec());
        block.setExerciseRationale("AI 응답 실패 시에도 부상 부위를 피하도록 구성한 저위험 대체 운동입니다.");
        block.setSubstitutionCandidates(new ArrayList<>());

        List<Prescription> prescriptions = new ArrayList<>();
        for (int i = 1; i <= exercise.sets(); i++) {
            Prescription p = new Prescription();
            p.setSetIndex(i);
            p.setSetType("working");
            p.setTargetReps(exercise.reps());
            p.setTargetWeightKg(null);
            p.setTargetRir(3);
            p.setTargetRestSec(exercise.restSec());
            prescriptions.add(p);
        }
        block.setPrescription(prescriptions);
        return block;
    }

    private int estimateFallbackTime(List<RoutineBlock> blocks) {
        int seconds = blocks.stream()
            .flatMap(block -> block.getPrescription().stream())
            .mapToInt(p -> 45 + p.getTargetRestSec())
            .sum();
        return Math.max(5, (int) Math.ceil(seconds / 60.0));
    }

    private record FallbackExercise(
        String exerciseId,
        String exerciseName,
        String movementPattern,
        List<String> primaryMuscles,
        String equipmentType,
        int sets,
        int reps,
        int restSec
    ) {
    }

    private AiRoutineRequest mapToAiRequest(RoutineGenerateRequest request, String userId,
                                              Optional<UserProfileEntity> profile) {
        List<String> preferred = profile
            .map(p -> p.getPreferredExerciseIds() != null ? p.getPreferredExerciseIds() : Collections.<String>emptyList())
            .orElse(Collections.emptyList());
        List<String> unpreferred = profile
            .map(p -> p.getUnpreferredExerciseIds() != null ? p.getUnpreferredExerciseIds() : Collections.<String>emptyList())
            .orElse(Collections.emptyList());

        return AiRoutineRequest.builder()
            .userId(userId)
            .targetSplitLabel(request.getTargetSplitLabel())
            .targetMuscles(normalizeTargetMuscles(request.getTargetMuscles()))
            .readinessLevel(request.getReadinessLevel())
            .timeAvailableMin(request.getTimeAvailableMin())
            .painAreas(request.getCurrentPainAreas() == null ? Collections.emptyList() :
                request.getCurrentPainAreas().stream()
                    .map(area -> Map.of("bodyPart", area))
                    .toList())
            .domsData(convertDomsToMap(request.getCurrentDoms()))
            .equipment(request.getUnavailableEquipment() == null ? List.of() : request.getUnavailableEquipment())
            .goal(request.getGoal())
            .userNote(request.getUserNote())
            .preferredExerciseIds(preferred)
            .unpreferredExerciseIds(unpreferred)
            .build();
    }

    private Map<String, Integer> convertDomsToMap(List<Doms> doms) {
        return MuscleMapper.convertDomsToMap(doms);
    }

    private List<String> normalizeTargetMuscles(List<String> targetMuscles) {
        return MuscleMapper.normalizeTargetMuscles(targetMuscles);
    }

    @Transactional
    public RoutineDraftResponse createManualDraft(String title) {
        String userId = securityUtils.getCurrentUserId();
        String resolvedTitle = (title != null && !title.isBlank()) ? title : "새 루틴";

        AiRoutineResponse manualResponse = new AiRoutineResponse();
        manualResponse.setSummaryTitle(resolvedTitle);
        manualResponse.setGenerationStatus(GenerationStatus.success);
        manualResponse.setStatusReasonCode(StatusReasonCode.none);
        manualResponse.setIsFallback(false);
        manualResponse.setTotalEstimatedTime(0);
        manualResponse.setRationaleSummary(new ArrayList<>());
        manualResponse.setRoutineBlocks(new ArrayList<>());
        manualResponse.setWarnings(new ArrayList<>());

        RoutineDraftEntity entity = RoutineDraftEntity.builder()
            .userId(userId)
            .generationStatus(GenerationStatus.success)
            .statusReasonCode(StatusReasonCode.none)
            .targetSplitLabel("custom")
            .isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest())
            .responsePayloadSnapshot(manualResponse)
            .rationaleSummary(new ArrayList<>())
            .build();

        return RoutineDraftResponse.fromEntity(routineDraftRepository.save(entity));
    }

    @Transactional
    public RoutineFinalResponse finalizeRoutine(String routineDraftId, RoutineFinalRequest request) {
        String currentUserId = securityUtils.getCurrentUserId();

        // Serialize retries of the hidden Start Workout write on the draft's unique key.
        RoutineDraftEntity draft = routineDraftRepository.findForUpdateById(routineDraftId)
            .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

        if (!draft.getUserId().equals(currentUserId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }

        var existing = routineFinalRepository.findByRoutineDraft_IdAndUserId(routineDraftId, currentUserId);
        if (existing.isPresent()) {
            RoutineFinalEntity previous = existing.get();
            if (!Objects.equals(previous.getTargetWorkoutDate(), request.getTargetWorkoutDate())
                || !Objects.equals(previous.getAcceptedWithoutEdits(), request.getAcceptedWithoutEdits())
                || !Objects.equals(previous.getUserEditSummary(), request.getUserEditSummary())
                || !objectMapper.valueToTree(previous.getFinalRoutinePayload())
                    .equals(objectMapper.valueToTree(request.getFinalRoutinePayload()))) {
                throw new BusinessException(ErrorCode.ROUTINE_ALREADY_FINALIZED);
            }
            return RoutineFinalResponse.fromEntity(previous);
        }

        RoutineFinalEntity finalEntity = RoutineFinalEntity.builder()
            .routineDraft(draft)
            .userId(currentUserId)
            .targetWorkoutDate(request.getTargetWorkoutDate())
            .targetSplitLabel(draft.getTargetSplitLabel() != null && !draft.getTargetSplitLabel().isBlank() ? draft.getTargetSplitLabel() : "custom")
            .finalRoutinePayload(request.getFinalRoutinePayload())
            .acceptedWithoutEdits(request.getAcceptedWithoutEdits())
            .userEditSummary(request.getUserEditSummary())
            .savedAt(LocalDateTime.now())
            .build();

        RoutineFinalEntity savedFinal = routineFinalRepository.save(finalEntity);
        // Manual and imported drafts have no AI adapter snapshot.
        if (draft.getAdapterRequestSnapshot() != null && !draft.isFallback()
            && draft.getGenerationStatus() == GenerationStatus.success && draft.getResponsePayloadSnapshot() != null) {
            quality.recordRoutineCorrections(currentUserId, draft.getResponsePayloadSnapshot().getRoutineBlocks(),
                request.getFinalRoutinePayload().getRoutineBlocks());
        }
        return RoutineFinalResponse.fromEntity(savedFinal);
    }

    public Page<RoutineFinalResponse> getMyFinalRoutines(Pageable pageable) {
        String userId = securityUtils.getCurrentUserId();

        return routineFinalRepository.findByUserId(userId, pageable)
            .map(RoutineFinalResponse::fromEntity);
    }

    public RoutineFinalResponse getFinalRoutine(String finalId) {
        String currentUserId = securityUtils.getCurrentUserId();

        RoutineFinalEntity finalEntity = routineFinalRepository.findById(finalId)
            .orElseThrow(() -> new BusinessException(ErrorCode.ROUTINE_NOT_FOUND));

        if (!finalEntity.getUserId().equals(currentUserId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }

        return RoutineFinalResponse.fromEntity(finalEntity);
    }
}
