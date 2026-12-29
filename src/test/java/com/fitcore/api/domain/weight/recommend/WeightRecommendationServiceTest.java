package com.fitcore.api.domain.weight.recommend;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import com.fitcore.api.domain.exercise.repository.ExerciseTierRepository;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.user.components.UserComponent;
import com.fitcore.api.domain.user.dto.PainAreas;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.weight.engine.WeightEngine;
import com.fitcore.api.domain.weight.feedback.WeightFeedbackService;
import com.fitcore.api.domain.weight.gym.WeightEquipmentService;
import com.fitcore.api.domain.weight.history.WeightHistoryService;
import com.fitcore.api.domain.weight.recommend.WeightRecommendRequest.PreviousSet;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionService;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.exception.BusinessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 엔진은 여기서 정한 답을 돌려준다. 확인하는 것은 엔진에 무엇을 묻고 그 답을 어떻게 거르는지이고, 계산 자체는 아니다. */
class WeightRecommendationServiceTest {
    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Seoul"));

    private final SecurityUtils security = mock(SecurityUtils.class);
    private final UserComponent users = mock(UserComponent.class);
    private final ExerciseTierRepository exercises = mock(ExerciseTierRepository.class);
    private final WeightHistoryService histories = mock(WeightHistoryService.class);
    private final WeightEquipmentService equipments = mock(WeightEquipmentService.class);
    private final WeightPrescriptionService trainer = mock(WeightPrescriptionService.class);
    private final WeightFeedbackService feedback = mock(WeightFeedbackService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<WeightPrescriptionService> trainers = mock(ObjectProvider.class);

    private final List<WeightEngine.Request> asked = new ArrayList<>();
    private WeightEngine.Recommendation answer = answer(62.5, "A", "INCREASE");
    private WeightRecommendationService service;

    @BeforeEach
    void setUp() {
        when(security.getCurrentUserId()).thenReturn("member");
        when(users.findById()).thenReturn(Optional.empty());
        when(trainers.getIfAvailable()).thenReturn(trainer);
        when(trainer.current(anyString())).thenReturn(Map.of());
        when(equipments.current(anyString(), any())).thenReturn(Map.of());
        when(histories.current(anyString())).thenReturn(history(false));
        when(feedback.record(any())).thenReturn("rec-1");
        service = new WeightRecommendationService(security, users, exercises, histories, equipments, trainers,
            feedback, request -> {
                asked.add(request);
                return answer;
            });
    }

    /** ../fc-weight-contract-1229/history.md 의 키를 글자 그대로 쓴다. */
    private static Map<String, Object> history(boolean pain) {
        Map<String, Object> set = new HashMap<>();
        set.put("kg", 60.0);
        set.put("reps", 8);
        set.put("rir", 2.0);
        set.put("rpe", null);
        set.put("failure", false);
        set.put("pain", false);
        set.put("poorForm", false);
        set.put("warmup", false);
        Map<String, Object> warmup = new HashMap<>(set);
        warmup.put("kg", 90.0);
        warmup.put("warmup", true);
        Map<String, Object> session = new HashMap<>();
        session.put("exerciseId", "30");
        session.put("equipmentId", null);
        session.put("unit", "KG");
        session.put("daysAgo", 3);
        session.put("sets", List.of(warmup, set));
        Map<String, Object> condition = new HashMap<>();
        condition.put("returning", true);
        condition.put("pain", pain);
        condition.put("fatigued", false);
        condition.put("sameMuscleMaintained", true);
        condition.put("leanMassChangePct", -1.5);
        Map<String, Object> history = new HashMap<>();
        history.put("exerciseId", "30");
        history.put("goal", "HYPERTROPHY");
        history.put("movement", "COMPOUND");
        history.put("kind", "BENCH");
        history.put("unit", "KG");
        history.put("history", List.of(session));
        history.put("condition", condition);
        history.put("recent", List.of(Map.of("date", "2026-12-26", "weightKg", 60.0, "reps", 8, "rir", 2.0)));
        return history;
    }

    private static WeightEngine.Recommendation answer(Double kg, String confidence, String action) {
        return new WeightEngine.Recommendation(kg, 6, 12, 1, 3, "KG", confidence, action, List.of("ENGINE_CODE"), "설명");
    }

    private static WeightRecommendRequest ask(Integer reps, Boolean pain, PreviousSet... sets) {
        return new WeightRecommendRequest("30", null, null, 2, reps, null, "normal", null, null, pain, List.of(sets));
    }

    private static PreviousSet done(Double kg, Integer reps, String type, Boolean failed, Boolean pain, String stop) {
        return new PreviousSet(kg, reps, 2.0, failed, false, pain, type, 90, stop);
    }

    private void refused(WeightRecommendation result, String reason) {
        assertThat(result.weightKg()).isNull();
        assertThat(result.confidence()).isEqualTo("LOW");
        assertThat(result.reasons()).contains(reason);
        assertThat(result.recommendationId()).isEqualTo("rec-1");
    }

    @Test
    void historyContractReachesTheEngineAndItsAnswerComesBackUnchanged() {
        WeightRecommendation result = service.recommend(ask(8, null, done(60.0, 8, "WORKING", false, false, null)));

        WeightEngine.Request request = asked.getFirst();
        assertThat(request.goal()).isEqualTo("HYPERTROPHY");
        assertThat(request.movement()).isEqualTo("COMPOUND");
        assertThat(request.kind()).isEqualTo("BENCH");
        assertThat(request.unit()).isEqualTo("KG");
        assertThat(request.history()).singleElement().satisfies(session -> {
            assertThat(session.daysAgo()).isEqualTo(3);
            assertThat(session.sets()).extracting(WeightEngine.SetLog::kg).containsExactly(90.0, 60.0);
        });
        assertThat(request.today()).singleElement().satisfies(set -> assertThat(set.reps()).isEqualTo(8));
        assertThat(request.condition()).isEqualTo(
            new WeightEngine.Condition("NORMAL", true, false, false, false, true, -1.5));
        assertThat(result).isEqualTo(new WeightRecommendation("rec-1", "30", 62.5, "HIGH", List.of("ENGINE_CODE"),
            false, List.of(new WeightRecommendation.Recent("2026-12-26", 60.0, 8, 2.0)), "weight-1", false, "KG"));
    }

    @Test
    void painInTheRequestHistoryOrEarlierSetsWinsOverTheEngineAndAFixedPrescription() {
        when(trainer.current("30")).thenReturn(Map.of("weightKg", 60.0, "fixed", true));

        List<WeightRecommendation> results = new ArrayList<>(List.of(
            service.recommend(ask(8, true)),
            service.recommend(ask(8, null, done(20.0, 5, "DROP", false, true, null))),
            service.recommend(ask(8, null, done(60.0, 5, null, false, false, "어깨 통증")))));
        when(histories.current("30")).thenReturn(history(true));
        results.add(service.recommend(ask(8, null)));

        assertThat(results).hasSize(4).allSatisfy(result -> {
            refused(result, "PAIN");
            assertThat(result.blocked()).isTrue();
            assertThat(result.exploration()).isFalse();
        });
        assertThat(asked).allSatisfy(request -> assertThat(request.condition().pain()).isTrue());
    }

    @Test
    void missingHistoryNeverYieldsAWeightEvenWithAFixedPrescriptionOrSetsDoneToday() {
        when(trainer.current("30")).thenReturn(Map.of("weightKg", 60.0, "fixed", true));
        Map<String, Object> empty = history(false);
        empty.put("history", List.of());
        Map<String, Object> noCondition = history(false);
        noCondition.remove("condition");
        for (Map<String, Object> missing : List.of(empty, noCondition, Map.<String, Object>of())) {
            when(histories.current("30")).thenReturn(missing);
            WeightRecommendation result = service.recommend(ask(8, null, done(60.0, 8, null, false, false, null)));
            refused(result, "NO_HISTORY");
            assertThat(result.exploration()).isTrue();
            assertThat(result.blocked()).isFalse();
        }
    }

    @Test
    void bodyweightHistoryIsKnownButHasNoKilograms() {
        Map<String, Object> set = new HashMap<>(Map.of("reps", 12, "warmup", false));
        Map<String, Object> history = history(false);
        history.put("unit", "BODYWEIGHT");
        history.put("history", List.of(Map.of("exerciseId", "47", "unit", "BODYWEIGHT", "daysAgo", 2, "sets", List.of(set))));
        when(histories.current("30")).thenReturn(history);
        WeightRecommendation result = service.recommend(ask(8, null));
        refused(result, "NO_LOAD");
        assertThat(result.exploration()).isFalse();
    }

    @Test
    void painThatCannotBeCheckedAgainstTheCatalogRefusesTheWeight() {
        UserProfileEntity profile = mock(UserProfileEntity.class);
        when(profile.getPainAreas()).thenReturn(List.of(new PainAreas("shoulder", null)));
        when(users.findById()).thenReturn(Optional.of(profile));
        refused(service.recommend(ask(8, null)), "PAIN_UNCHECKED");

        when(exercises.existsById(30L)).thenReturn(true);
        assertThat(service.recommend(ask(8, null)).weightKg()).isEqualTo(62.5);
        refused(service.recommend(new WeightRecommendRequest(
            "030", null, null, 1, 8, null, null, null, null, null, null)), "PAIN_UNCHECKED");
    }

    @Test
    void equipmentAndTrainerLimitsAreForwarded() {
        when(equipments.current("30", "gym-1"))
            .thenReturn(Map.of("id", "gym-1", "unitKg", 5.0, "weightsKg", List.of(55, 60, 62.5), "unit", "KG"));
        when(trainer.current("30")).thenReturn(Map.of("weightKg", 60, "fixed", false, "maxWeightKg", 70, "unitKg", 1.0));
        answer = answer(60.0, "B", "KEEP");

        WeightRecommendation result = service.recommend(new WeightRecommendRequest(
            "30", null, "gym-1", 1, 8, 2.0, "LOW", 5.0, 0, false, null));

        WeightEngine.Request request = asked.getFirst();
        assertThat(request.equipmentId()).isEqualTo("gym-1");
        assertThat(request.availableKg()).containsExactly(55.0, 60.0, 62.5);
        assertThat(request.stepKg()).isNull();
        assertThat(request.limits()).isEqualTo(new WeightEngine.Constraints(null, 70.0, null, false, false));
        assertThat(request.condition().fatigued()).isTrue();
        assertThat(result.weightKg()).isEqualTo(60.0);
        assertThat(result.confidence()).isEqualTo("MEDIUM");

        answer = answer(72.5, "S", "INCREASE");
        refused(service.recommend(ask(8, null)), "OVER_LIMIT");
        // 상한을 따로 정하지 않았으면 고정하지 않은 처방 중량을 넘지 않는다.
        when(trainer.current("30")).thenReturn(Map.of("weightKg", 60, "fixed", false));
        answer = answer(62.5, "S", "INCREASE");
        refused(service.recommend(ask(8, null)), "OVER_LIMIT");
    }

    @Test
    @SuppressWarnings("unchecked")
    void trainingAtTheDeloadedWeightDoesNotLowerItAgain() {
        Map<String, Object> history = history(false);
        Map<String, Object> older = ((List<Map<String, Object>>) history.get("history")).getFirst();
        Map<String, Object> deloaded = new HashMap<>(older);
        deloaded.put("daysAgo", 1);
        deloaded.put("sets", List.of(Map.of("kg", 54.0, "reps", 8, "warmup", false)));
        history.put("history", List.of(deloaded, older));
        when(histories.current("30")).thenReturn(history);

        for (Map<String, Object> prescription : List.<Map<String, Object>>of(Map.of("deloadPercent", 10),
            Map.of("deloadPercent", 10, "weightKg", 60), Map.of("deloadPercent", 10, "weightKg", 60, "fixed", true))) {
            when(trainer.current("30")).thenReturn(prescription);
            service.recommend(ask(8, null));
        }
        assertThat(asked).extracting(request -> request.limits().maxKg()).containsExactly(54.0, 54.0, 54.0);
    }

    @Test
    void fixedPrescriptionIsForwardedAndADeloadPercentLowersItThroughTheLastDay() {
        when(trainer.current("30")).thenReturn(Map.of("weightKg", 60.0, "fixed", true));
        service.recommend(ask(8, null));
        for (LocalDate until : List.of(TODAY, TODAY.minusDays(1))) {
            when(trainer.current("30")).thenReturn(
                Map.of("weightKg", 60.0, "fixed", true, "deloadUntil", until.toString(), "deloadPercent", 10));
            service.recommend(ask(8, null));
        }
        when(trainer.current("30")).thenReturn(Map.of("deloadPercent", 20));
        service.recommend(ask(8, null));
        when(trainer.current("30")).thenReturn(Map.of("deloadUntil", TODAY.toString()));
        service.recommend(ask(8, null));

        assertThat(asked).extracting(request -> request.limits().fixedKg())
            .containsExactly(60.0, null, 60.0, null, null);
        assertThat(asked).extracting(request -> request.limits().maxKg())
            .containsExactly(null, 54.0, null, 48.0, null);
        assertThat(asked).extracting(request -> request.condition().deload())
            .containsExactly(false, true, false, true, true);
    }

    @Test
    void theStepComesFromTheMachineAndOnlyWithoutOneFromTheTrainer() {
        when(trainer.current("30")).thenReturn(Map.of("unitKg", 1.0));
        service.recommend(ask(8, null));
        when(equipments.current("30", null)).thenReturn(
            Map.of("id", "g", "unitKg", 5.0, "weightsKg", List.of(), "unit", "KG"));
        service.recommend(ask(8, null));
        assertThat(asked).extracting(WeightEngine.Request::stepKg).containsExactly(1.0, 5.0);
    }

    @ParameterizedTest
    @CsvSource({"HYPERTROPHY,4,STRENGTH", "STRENGTH,8,HYPERTROPHY", "BEGINNER,4,BEGINNER", "BEGINNER,15,ENDURANCE",
        "STRENGTH,,STRENGTH"})
    void theRepTargetPicksTheRangeTheEngineCalculatesFor(String usual, Integer reps, String expected) {
        Map<String, Object> history = history(false);
        history.put("goal", usual);
        when(histories.current("30")).thenReturn(history);
        service.recommend(ask(reps, null));
        assertThat(asked.getFirst().goal()).isEqualTo(expected);
    }

    @Test
    void aWeightMeantForFewerRepsOrLessReserveIsRefused() {
        refused(service.recommend(ask(13, null)), "TARGET_OUT_OF_RANGE");
        assertThat(service.recommend(ask(12, null)).weightKg()).isEqualTo(62.5);
        when(trainer.current("30")).thenReturn(Map.of("maxReps", 12, "targetRir", 4));
        refused(service.recommend(ask(8, null)), "TARGET_OUT_OF_RANGE");
    }

    @Test
    void assistedSetsAreNotAbilityAndASetFailedWithoutRepsStopsTheSuggestion() {
        service.recommend(ask(8, null, done(80.0, 5, "ASSISTED", false, false, null),
            done(80.0, 5, "FORCED", false, false, null), done(40.0, 10, "DROP", false, false, null),
            done(30.0, 10, "warmup", false, false, null), done(null, 10, null, false, false, null)));
        assertThat(asked.getFirst().today()).singleElement().satisfies(set -> {
            assertThat(set.kg()).isEqualTo(30.0);
            assertThat(set.warmup()).isTrue();
        });
        refused(service.recommend(ask(8, null, done(60.0, 0, null, true, false, null))), "FAILED_SET");
    }

    @ParameterizedTest
    @CsvSource({",KEEP,NO_LOAD", "60,STOP,NO_LOAD", "60,NO_LOAD,NO_LOAD", "0,KEEP,OUT_OF_RANGE",
        "500.5,INCREASE,OUT_OF_RANGE", "NaN,KEEP,OUT_OF_RANGE"})
    void unusableEngineAnswersBecomeNull(Double kg, String action, String reason) {
        answer = answer(kg, "S", action);
        WeightRecommendation result = service.recommend(ask(8, null));
        refused(result, reason);
        assertThat(result.blocked()).isEqualTo("STOP".equals(action));
    }

    @Test
    void valuesTheEngineRejectsDoNotFailTheRequest() {
        service = new WeightRecommendationService(security, users, exercises, histories, equipments, trainers,
            feedback, request -> {
                throw new IllegalArgumentException("bad");
            });
        refused(service.recommend(ask(8, null)), "INVALID_INPUT");
    }

    @Test
    void anUnknownExplicitMachineIsAnErrorAndNotReplaced() {
        assertThatThrownBy(() -> service.recommend(new WeightRecommendRequest(
            "30", null, "someone-else", 1, 8, null, null, null, null, null, null)))
            .isInstanceOf(BusinessException.class);
        assertThat(asked).isEmpty();
        verifyNoInteractions(feedback);
    }

    @Test
    void onlyTheContractKeysAreStoredWithoutHealthReasonsOrPastWorkouts() {
        when(trainer.current("30")).thenReturn(Map.of("minReps", 7, "note", "비공개 메모"));
        service.recommend(ask(8, null));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> stored = ArgumentCaptor.forClass(Map.class);
        verify(feedback).record(stored.capture());
        assertThat(stored.getValue()).containsOnlyKeys("recommendationId", "exerciseId", "weightKg", "confidence",
            "reasons", "exploration", "recent", "version", "blocked", "unit", "equipmentId", "setIndex", "minReps",
            "maxReps", "sleepHours", "readiness");
        assertThat(stored.getValue()).containsEntry("sleepHours", null).containsEntry("readiness", "NORMAL")
            .containsEntry("weightKg", 62.5).containsEntry("setIndex", 2)
            .containsEntry("minReps", 7).containsEntry("maxReps", 12).containsEntry("unit", "KG")
            .containsEntry("reasons", List.of()).containsEntry("recent", List.of());
    }

    // ---- 단위 ----

    /** 지금 고른 장비. */
    private void machine(String unit) {
        Map<String, Object> machine = new HashMap<>(Map.of("id", "gym-1", "unitKg", 1.0, "weightsKg", List.of()));
        machine.put("unit", unit);
        when(equipments.current("30", null)).thenReturn(machine);
    }

    /** 운동 기록에는 장비가 없다. 장비를 아는 것은 그 장비로 남긴 결과뿐이다. */
    private static Map<String, Object> session(String equipmentId, String unit, int daysAgo, double kg, boolean pain) {
        Map<String, Object> session = new HashMap<>(Map.of("exerciseId", "30", "daysAgo", daysAgo, "sets",
            List.of(Map.of("kg", kg, "reps", 12, "rir", 2.0, "pain", pain, "warmup", false))));
        session.put("equipmentId", equipmentId);
        session.put("unit", unit);
        return session;
    }

    private void sessions(List<Map<String, Object>> sessions) {
        Map<String, Object> history = history(false);
        history.put("condition", Map.of("returning", false, "pain", false));
        history.put("history", sessions);
        when(histories.current("30")).thenReturn(history);
    }

    private static PreviousSet done(String unit, double kg, String type, boolean failed) {
        return new PreviousSet(kg, 8, 2.0, failed, false, false, type, 90, null, unit);
    }

    @Test
    void aMachineOfUnknownUnitGetsNoWeightAndNoGuessedUnit() {
        machine(null);
        when(trainer.current("30")).thenReturn(Map.of("weightKg", 60.0, "fixed", true));
        WeightRecommendation result = service.recommend(ask(8, null, done(60.0, 8, "WORKING", false, false, null)));
        refused(result, "UNIT_UNKNOWN");
        assertThat(result.unit()).isNull();
        assertThat(result.recent()).as("The member's own log stays visible, without a unit").hasSize(1);
        assertThat(asked).isEmpty();

        refused(service.recommend(ask(8, true)), "PAIN");
        assertThat(service.recommend(ask(8, true)).blocked()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PER_HAND_KG", "ASSIST_KG"})
    void loggedKilogramsAreNeverReadAsPerHandOrAssistance(String unit) {
        machine(unit);
        when(equipments.measuredInOtherUnits("30")).thenReturn(true);
        WeightRecommendation result = service.recommend(ask(8, null));
        refused(result, "UNIT_MISMATCH");
        assertThat(result.unit()).isEqualTo(unit);
        assertThat(result.recent()).isEmpty();
        assertThat(result.exploration()).isTrue();
        assertThat(asked).singleElement().satisfies(request -> {
            assertThat(request.unit()).isEqualTo(unit);
            assertThat(request.history()).isEmpty();
        });
        // 단위만 같고 어느 장비인지 모르는 기록도 믿지 않는다.
        sessions(List.of(session(null, unit, 2, 20, false)));
        refused(service.recommend(ask(8, null)), "UNIT_MISMATCH");
    }

    @Test
    void onlyThisMachinesOwnUnitIsCalculatedWithButPainElsewhereStillCounts() {
        service = new WeightRecommendationService(security, users, exercises, histories, equipments, trainers,
            feedback, request -> {
                asked.add(request);
                return WeightEngine.recommend(request);
            });
        machine("PER_HAND_KG");
        when(equipments.measuredInOtherUnits("30")).thenReturn(true);
        List<Map<String, Object>> own = List.of(session("gym-1", "PER_HAND_KG", 2, 20, false),
            session("gym-1", "PER_HAND_KG", 4, 20, false));
        for (boolean pain : new boolean[] {false, true}) {
            List<Map<String, Object>> all = new ArrayList<>(own);
            all.add(session(null, "KG", 1, 60, pain));
            sessions(all);
            WeightRecommendation result = service.recommend(ask(8, null));
            assertThat(result.unit()).isEqualTo("PER_HAND_KG");
            if (pain) {
                assertThat(result.reasons()).contains("RECENT_PAIN");
                assertThat(result.weightKg()).isEqualTo(18.0);
            } else {
                assertThat(result.weightKg()).isEqualTo(21.0);
            }
        }
        assertThat(asked).flatExtracting(WeightEngine.Request::history).flatExtracting(WeightEngine.Session::sets)
            .extracting(WeightEngine.SetLog::kg).containsOnly(20.0, null);
    }

    @Test
    void trainerKilogramsHaveNoUnitSoTheyAreNotAppliedToOneHandOrAssistance() {
        when(equipments.measuredInOtherUnits("30")).thenReturn(true);
        for (String unit : List.of("PER_HAND_KG", "ASSIST_KG")) {
            machine(unit);
            sessions(List.of(session("gym-1", unit, 2, 20, false)));
            answer = answer(20.0, "A", "KEEP");
            when(trainer.current("30")).thenReturn(Map.of());
            assertThat(service.recommend(ask(8, null)).weightKg()).isEqualTo(20.0);
            for (Map<String, Object> prescription : List.<Map<String, Object>>of(Map.of("maxWeightKg", 50),
                Map.of("weightKg", 40), Map.of("weightKg", 40, "fixed", true))) {
                when(trainer.current("30")).thenReturn(prescription);
                asked.clear();
                refused(service.recommend(ask(8, null)), "TRAINER_UNIT_UNKNOWN");
                assertThat(asked.getFirst().limits()).isEqualTo(
                    new WeightEngine.Constraints(null, null, null, false, false));
            }
        }
        // 비율은 같은 장비의 기록에서 구하므로 한 손 무게에는 맞는다. 보조 무게는 줄이면 오히려 어려워진다.
        when(trainer.current("30")).thenReturn(Map.of("deloadPercent", 10));
        refused(service.recommend(ask(8, null)), "TRAINER_UNIT_UNKNOWN");
        machine("PER_HAND_KG");
        sessions(List.of(session("gym-1", "PER_HAND_KG", 2, 20, false)));
        refused(service.recommend(ask(8, null)), "OVER_LIMIT");
        assertThat(asked.getLast().limits().maxKg()).isEqualTo(18.0);
    }

    @Test
    void setsDoneTodayCountOnlyInTheUnitTheyWereDoneIn() {
        assertThat(service.recommend(ask(8, null, done("KG", 60, "WORKING", false))).weightKg()).isEqualTo(62.5);
        refused(service.recommend(ask(8, null, done("PER_HAND_KG", 20, "WORKING", false))), "UNIT_MISMATCH");
        assertThat(asked.getLast().today()).isEmpty();

        machine("PER_HAND_KG");
        when(equipments.measuredInOtherUnits("30")).thenReturn(true);
        sessions(List.of(session("gym-1", "PER_HAND_KG", 2, 20, false)));
        answer = answer(20.0, "A", "KEEP");
        assertThat(service.recommend(ask(8, null, done("PER_HAND_KG", 20, "WORKING", false))).weightKg()).isEqualTo(20.0);
        assertThat(asked.getLast().today()).hasSize(1);
        assertThat(service.recommend(ask(8, null, done(null, 40, "WARMUP", false))).weightKg()).isEqualTo(20.0);
        for (String other : new String[] {null, "KG", "ASSIST_KG"}) {
            refused(service.recommend(ask(8, null, done(other, 40, "WORKING", true))), "UNIT_MISMATCH");
            assertThat(asked.getLast().today()).isEmpty();
        }
    }

    @Test
    void logsAreNotTotalKilogramsOnceTheExerciseIsAlsoDonePerHandOrAssisted() {
        when(equipments.measuredInOtherUnits("30")).thenReturn(true);
        WeightRecommendation result = service.recommend(ask(8, null));
        refused(result, "UNIT_UNKNOWN");
        assertThat(result.unit()).isNull();

        machine("KG");
        result = service.recommend(ask(8, null));
        refused(result, "UNIT_UNKNOWN");
        assertThat(result.unit()).isEqualTo("KG");
        assertThat(result.recent()).isEmpty();

        sessions(List.of(session("gym-1", "KG", 2, 60, false), session(null, "KG", 1, 20, false)));
        assertThat(service.recommend(ask(8, null)).weightKg()).isEqualTo(62.5);
        assertThat(asked.getLast().history()).extracting(WeightEngine.Session::equipmentId).containsExactly("gym-1");
        refused(service.recommend(ask(8, null, done(null, 20, "WORKING", false))), "UNIT_MISMATCH");
    }

    @Test
    void bodyweightAndTimedExercisesNameTheirOwnUnit() {
        Map<String, Object> history = history(false);
        history.put("history", List.of(Map.of("exerciseId", "30", "unit", "BODYWEIGHT", "daysAgo", 2,
            "sets", List.of(Map.of("reps", 12, "warmup", false)))));
        history.put("unit", "BODYWEIGHT");
        Map<String, Object> reps = new HashMap<>(Map.of("date", "2026-12-26", "reps", 12));
        history.put("recent", List.of(reps));
        when(histories.current("30")).thenReturn(history);
        assertThat(service.recommend(ask(8, null)).unit()).isEqualTo("BODYWEIGHT");

        machine("ASSIST_KG");
        WeightRecommendation assisted = service.recommend(ask(8, null));
        refused(assisted, "UNIT_MISMATCH");
        assertThat(assisted.unit()).isEqualTo("ASSIST_KG");
        assertThat(assisted.recent()).as("Repetitions cannot be misread").hasSize(1);

        history.put("unit", "SECONDS");
        assertThat(service.recommend(ask(8, null)).unit()).isEqualTo("SECONDS");
    }

    @Test
    void theSharedDemoAccountNeitherReadsNorStoresAnything() {
        when(security.getCurrentUserId()).thenReturn(JwtFilter.DEMO_USER_ID);
        WeightRecommendation result = service.recommend(ask(8, null));
        assertThat(result.weightKg()).isNull();
        assertThat(result.recommendationId()).isNull();

        Prescription set = set(1, "working", 70);
        assertThat(service.overrideWeights(List.of(block("30", set)), "normal", Set.of())).isEmpty();
        assertThat(set.getTargetWeightKg()).isNull();
        verifyNoInteractions(histories, equipments, trainer, feedback, users);
        assertThat(asked).isEmpty();
    }

    @Test
    void routineWeightsAreReplacedPerWorkingSetAndOthersAreCleared() {
        when(feedback.record(any())).thenReturn("a", "b");
        Prescription warmup = set(1, "warmup", 40);
        Prescription first = set(2, "working", 200);
        Prescription second = set(3, "WORKING", 200);

        var decided = service.overrideWeights(List.of(block("30", warmup, first, second)), "high", Set.of());

        assertThat(warmup.getTargetWeightKg()).isNull();
        assertThat(first.getTargetWeightKg()).isEqualByComparingTo("62.5");
        assertThat(second.getTargetWeightKg()).isEqualByComparingTo("62.5");
        assertThat(decided).hasSize(2);
        assertThat(decided.get(first).recommendationId()).isEqualTo("a");
        assertThat(decided.get(second).recommendationId()).isEqualTo("b");
        assertThat(first.getWeightRecommendation()).isNull();
        verify(histories, times(1)).current("30");
        assertThat(asked).allSatisfy(request -> {
            assertThat(request.plannedSets()).isEqualTo(2);
            assertThat(request.condition().readiness()).isEqualTo("HIGH");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"history", "trainer", "equipment", "record"})
    void aFailedLookupAfterTheAiCallOnlyClearsThatExercise(String broken) {
        RuntimeException down = new IllegalStateException("down");
        switch (broken) {
            case "history" -> when(histories.current("30")).thenThrow(down);
            case "trainer" -> when(trainer.current("30")).thenThrow(down);
            case "equipment" -> when(equipments.current("30", null)).thenThrow(down);
            case "record" -> when(feedback.record(any())).thenThrow(down).thenReturn("ok");
        }
        Prescription failed = set(1, "working", 70);
        Prescription fine = set(1, "working", 70);

        var decided = service.overrideWeights(List.of(block("30", failed), block("31", fine)), "normal", Set.of());

        assertThat(failed.getTargetWeightKg()).isNull();
        assertThat(fine.getTargetWeightKg()).isEqualByComparingTo("62.5");
        assertThat(decided).containsOnlyKeys(fine);
    }

    @Test
    void aFailureOnALaterSetLeavesNoPartlyFilledExercise() {
        when(feedback.record(any())).thenReturn("a").thenThrow(new IllegalStateException("down"));
        Prescription first = set(1, "working", 70);
        Prescription second = set(2, "working", 70);
        assertThat(service.overrideWeights(List.of(block("30", first, second)), "normal", Set.of())).isEmpty();
        assertThat(first.getTargetWeightKg()).isNull();
        assertThat(second.getTargetWeightKg()).isNull();
    }

    @Test
    void aRoutineExerciseOutsideTheCatalogGetsNoWeightWhilePainIsReported() {
        Prescription set = set(1, "working", 70);
        var decided = service.overrideWeights(List.of(block("barbell_bench_press", set)), "normal", Set.of("knee"));
        assertThat(set.getTargetWeightKg()).isNull();
        refused(decided.get(set), "PAIN_UNCHECKED");
    }

    @Test
    void memberFeedbackIsReadOnlyAfterTheTrainerIsAllowed() {
        when(feedback.forMember("m")).thenReturn(List.of(Map.of("recommendationId", "r")));
        assertThat(service.memberFeedback("m")).hasSize(1);
        InOrder order = inOrder(trainer, feedback);
        order.verify(trainer).requireTrainerRead("m");
        order.verify(feedback).forMember("m");
        order.verify(trainer).requireTrainerRead("m");
    }

    @Test
    void feedbackReadWhileSharingWasRevokedIsNotReturned() {
        doNothing().doThrow(new IllegalStateException("revoked")).when(trainer).requireTrainerRead("m");
        assertThatThrownBy(() -> service.memberFeedback("m")).hasMessage("revoked");
    }

    @Test
    void deniedOrMissingTrainerAccessNeverReadsFeedback() {
        doThrow(new IllegalStateException("denied")).when(trainer).requireTrainerRead("m");
        assertThatThrownBy(() -> service.memberFeedback("m")).hasMessage("denied");
        when(trainers.getIfAvailable()).thenReturn(null);
        assertThatThrownBy(() -> service.memberFeedback("m")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(feedback);
    }

    private static Prescription set(int index, String type, int kg) {
        Prescription set = new Prescription();
        set.setSetIndex(index);
        set.setSetType(type);
        set.setTargetReps(8);
        set.setTargetWeightKg(BigDecimal.valueOf(kg));
        return set;
    }

    private static RoutineBlock block(String exerciseId, Prescription... sets) {
        RoutineBlock block = new RoutineBlock();
        block.setExerciseId(exerciseId);
        block.setPrescription(List.of(sets));
        return block;
    }
}
