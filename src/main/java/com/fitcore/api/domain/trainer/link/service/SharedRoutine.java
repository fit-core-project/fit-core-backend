package com.fitcore.api.domain.trainer.link.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.response.RoutineDraftResponse;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * The part of a trainer's routine that may reach a member. Built field by field into new objects, so a field added
 * to the source later stays private until it is listed here. Title, rationale, warnings, exercise notes,
 * substitution reasons, weights and every owner identifier are left out.
 */
record SharedRoutine(List<RoutineBlock> blocks, int totalEstimatedTime) {
    static final String TITLE = "가져온 루틴";
    static final String SPLIT_LABEL = "custom";

    private static final int MAX_ITEMS = 100;
    private static final int MAX_TEXT = 128;
    private static final int MAX_REPS = 999;
    private static final int MAX_REST_SEC = 3600;
    private static final int MAX_RIR = 10;
    private static final int MAX_MINUTES = 600;
    private static final Pattern EXERCISE_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    /** Terms separated by commas or slashes. A space inside a term would let sentences through. */
    private static final Pattern VOCABULARY =
        Pattern.compile("[A-Za-z][A-Za-z_-]{0,31}( ?[,/] ?[A-Za-z][A-Za-z_-]{0,31}){0,9}");
    private static final Pattern MUSCLE = Pattern.compile("[A-Za-z][A-Za-z_-]{0,63}");
    private static final Pattern SET_TYPE = Pattern.compile("[A-Za-z][A-Za-z_-]{0,15}");

    /** Empty when the routine cannot be played as a whole. Exercises are never dropped silently. */
    static Optional<SharedRoutine> from(FinalRoutinePayload source) {
        if (source == null || !hasItems(source.getRoutineBlocks())) return Optional.empty();

        List<RoutineBlock> blocks = new ArrayList<>();
        for (RoutineBlock original : source.getRoutineBlocks()) {
            RoutineBlock block = copy(original, blocks.size() + 1);
            if (block == null) return Optional.empty();
            blocks.add(block);
        }

        AiRoutineResponse estimate = new AiRoutineResponse();
        estimate.setRoutineBlocks(blocks);
        if (between(source.getTotalEstimatedTime(), 1, MAX_MINUTES)) {
            estimate.setTotalEstimatedTime(source.getTotalEstimatedTime());
        }
        return Optional.of(new SharedRoutine(blocks, RoutineDraftResponse.resolveTotalEstimatedTime(estimate)));
    }

    /** Same shape as a manual draft, so the existing editor and player accept it. */
    AiRoutineResponse toDraftSnapshot() {
        AiRoutineResponse snapshot = new AiRoutineResponse();
        snapshot.setGenerationStatus(GenerationStatus.success);
        snapshot.setStatusReasonCode(StatusReasonCode.none);
        snapshot.setIsFallback(false);
        snapshot.setTotalEstimatedTime(totalEstimatedTime);
        snapshot.setSummaryTitle(TITLE);
        snapshot.setRationaleSummary(new ArrayList<>());
        snapshot.setRoutineBlocks(blocks);
        snapshot.setWarnings(new ArrayList<>());
        return snapshot;
    }

    FinalRoutinePayload toFinalPayload() {
        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setFallback(false);
        payload.setGenerationStatus(GenerationStatus.success);
        payload.setStatusReasonCode(StatusReasonCode.none);
        payload.setTotalEstimatedTime(totalEstimatedTime);
        payload.setSummaryTitle(TITLE);
        payload.setRationaleSummary(new ArrayList<>());
        payload.setRoutineBlocks(blocks);
        payload.setWarnings(new ArrayList<>());
        return payload;
    }

    /** One visible line: control, bidi and zero-width characters cannot disguise a name. */
    static String cleanText(String value) {
        return value == null ? "" : value.replaceAll("[\\p{C}\\s]+", " ").strip();
    }

    private static RoutineBlock copy(RoutineBlock source, int order) {
        if (source == null || !hasItems(source.getPrescription())
            || !between(source.getDefaultRestSec(), 0, MAX_REST_SEC)) {
            return null;
        }
        String exerciseId = matching(EXERCISE_ID, source.getExerciseId(), null);
        String exerciseName = cleanText(source.getExerciseName());
        if (exerciseId == null || !between(exerciseName.length(), 1, MAX_TEXT)) return null;

        List<Prescription> sets = new ArrayList<>();
        for (Prescription original : source.getPrescription()) {
            Prescription set = copy(original, sets.size() + 1);
            if (set == null) return null;
            sets.add(set);
        }

        RoutineBlock block = new RoutineBlock();
        block.setOrder(order);
        block.setExerciseId(exerciseId);
        block.setExerciseName(exerciseName);
        block.setMovementPattern(matching(VOCABULARY, source.getMovementPattern(), null));
        block.setPrimaryMuscles(source.getPrimaryMuscles() == null ? List.of() : source.getPrimaryMuscles().stream()
            .filter(muscle -> matching(MUSCLE, muscle, null) != null)
            .limit(MAX_ITEMS)
            .toList());
        block.setEquipmentType(matching(VOCABULARY, source.getEquipmentType(), null));
        block.setDefaultRestSec(source.getDefaultRestSec());
        block.setPrescription(sets);
        block.setExerciseRationale("");
        block.setSubstitutionCandidates(List.of());
        return block;
    }

    private static Prescription copy(Prescription source, int setIndex) {
        if (source == null || !between(source.getTargetReps(), 1, MAX_REPS)
            || !between(source.getTargetRestSec(), 0, MAX_REST_SEC) || !between(source.getTargetRir(), 0, MAX_RIR)) {
            return null;
        }
        Prescription set = new Prescription();
        set.setSetIndex(setIndex);
        set.setSetType(matching(SET_TYPE, source.getSetType(), "working"));
        set.setTargetReps(source.getTargetReps());
        set.setTargetWeightKg(null);
        set.setTargetRir(source.getTargetRir());
        set.setTargetRestSec(source.getTargetRestSec());
        return set;
    }

    private static String matching(Pattern allowed, String value, String fallback) {
        return value != null && allowed.matcher(value).matches() ? value : fallback;
    }

    private static boolean hasItems(List<?> items) {
        return items != null && between(items.size(), 1, MAX_ITEMS);
    }

    private static boolean between(int value, int min, int max) {
        return value >= min && value <= max;
    }
}
