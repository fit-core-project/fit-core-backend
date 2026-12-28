package com.fitcore.api.domain.trainer.link.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.global.error.exception.BusinessException;

class SharedRoutineTest {

    @Test
    void vocabularyFieldsRejectFreeTextAndNumbersAreKept() {
        FinalRoutinePayload source = playable();
        RoutineBlock block = source.getRoutineBlocks().getFirst();
        block.setExerciseName(" Bench\u202E\u0000\n Press ");
        block.setMovementPattern("010-1234-5678");
        block.setEquipmentType("BARBELL, BENCH");
        block.setPrimaryMuscles(new ArrayList<>(Arrays.asList("chest", "무릎 수술", null, "front-deltoids")));
        block.getPrescription().getFirst().setSetType("김회원 전용");

        RoutineBlock copy = SharedRoutine.from(source).orElseThrow().blocks().getFirst();

        assertThat(copy.getExerciseName()).isEqualTo("Bench Press");
        assertThat(copy.getMovementPattern()).isNull();
        assertThat(copy.getEquipmentType()).isEqualTo("BARBELL, BENCH");
        assertThat(copy.getPrimaryMuscles()).containsExactly("chest", "front-deltoids");
        assertThat(copy.getPrescription().getFirst().getSetType()).isEqualTo("working");
        assertThat(copy.getPrescription().getFirst().getTargetReps()).isEqualTo(8);
        assertThat(copy.getPrescription().getFirst().getTargetRestSec()).isEqualTo(120);
        assertThat(copy).isNotSameAs(block);

        block.setEquipmentType("Kim Minsu, knee surgery");
        assertThat(SharedRoutine.from(source).orElseThrow().blocks().getFirst().getEquipmentType()).isNull();
    }

    @Test
    void exerciseIdMustBeAnIdentifierNotASentence() {
        FinalRoutinePayload source = playable();
        for (String id : List.of("30", "ex_1", "barbell_bench_press")) {
            source.getRoutineBlocks().getFirst().setExerciseId(id);
            assertThat(SharedRoutine.from(source).orElseThrow().blocks().getFirst().getExerciseId()).isEqualTo(id);
        }
        for (String id : List.of("Kim Minsu 010-1234-5678", "김회원", "a\nb", "x".repeat(129))) {
            source.getRoutineBlocks().getFirst().setExerciseId(id);
            assertThat(SharedRoutine.from(source)).as(id).isEmpty();
        }
    }

    @Test
    void missingTimeIsEstimatedFromTheSets() {
        FinalRoutinePayload source = playable();
        source.setTotalEstimatedTime(45);
        assertThat(SharedRoutine.from(source).orElseThrow().totalEstimatedTime()).isEqualTo(45);
        source.setTotalEstimatedTime(0);
        assertThat(SharedRoutine.from(source).orElseThrow().totalEstimatedTime()).isEqualTo(2);
    }

    @Test
    void anUnplayablePartRejectsTheWholeRoutineInsteadOfDroppingIt() {
        List<Consumer<FinalRoutinePayload>> defects = List.of(
            payload -> payload.setRoutineBlocks(null),
            payload -> payload.setRoutineBlocks(List.of()),
            payload -> payload.getRoutineBlocks().add(null),
            payload -> payload.getRoutineBlocks().getFirst().setExerciseId(" "),
            payload -> payload.getRoutineBlocks().getFirst().setExerciseName("\u200B"),
            payload -> payload.getRoutineBlocks().getFirst().setExerciseName("x".repeat(129)),
            payload -> payload.getRoutineBlocks().getFirst().setPrescription(List.of()),
            payload -> payload.getRoutineBlocks().getFirst().getPrescription().getFirst().setTargetReps(0),
            payload -> payload.getRoutineBlocks().getFirst().getPrescription().getFirst().setTargetRestSec(-1));

        assertThat(SharedRoutine.from(null)).isEmpty();
        for (Consumer<FinalRoutinePayload> defect : defects) {
            FinalRoutinePayload source = playable();
            defect.accept(source);
            assertThat(SharedRoutine.from(source)).as("defect %d", defects.indexOf(defect)).isEmpty();
        }
    }

    @Test
    void codesAreRandomAndHashingToleratesHowPeopleTypeThem() {
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < 1000; i++) codes.add(InviteCodes.generate());
        assertThat(codes).hasSize(1000).allMatch(code -> code.matches("[0-9A-HJKMNP-TV-Z]{16}"));

        assertThat(InviteCodes.hash("o1il-abcd efgh-jkmn")).isEqualTo(InviteCodes.hash("0111ABCDEFGHJKMN"));
        assertThat(InviteCodes.hash("0111ABCDEFGHJKMN")).hasSize(64).isNotEqualTo(InviteCodes.hash("0111ABCDEFGHJKMP"));
        for (String bad : Arrays.asList(null, "", "  ", "A".repeat(65))) {
            assertThatThrownBy(() -> InviteCodes.hash(bad)).isInstanceOf(BusinessException.class);
        }
    }

    private static FinalRoutinePayload playable() {
        Prescription set = new Prescription();
        set.setSetIndex(1);
        set.setSetType("working");
        set.setTargetReps(8);
        set.setTargetRestSec(120);

        RoutineBlock block = new RoutineBlock();
        block.setOrder(1);
        block.setExerciseId("30");
        block.setExerciseName("Bench Press");
        block.setPrescription(new ArrayList<>(List.of(set)));

        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setRoutineBlocks(new ArrayList<>(List.of(block)));
        return payload;
    }
}
