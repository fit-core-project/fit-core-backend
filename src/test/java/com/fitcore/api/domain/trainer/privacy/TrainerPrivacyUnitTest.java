package com.fitcore.api.domain.trainer.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.global.error.exception.BusinessException;

class TrainerPrivacyUnitTest {

    @Test
    void accessIsDeniedWhenTheAdapterIsNotInstalled() {
        PrivacyAccessGate gate = new PrivacyAccessGate(
            new DefaultListableBeanFactory().getBeanProvider(PrivacyAccess.class));
        assertThat(gate.activeMemberEpoch("user")).isEmpty();
        assertThatThrownBy(() -> gate.requireMember("user")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> gate.requireAdmin("user")).isInstanceOf(BusinessException.class);
    }

    @Test
    void reportRunsOnMondayWednesdayAndFridayNightInKorea() throws Exception {
        Scheduled schedule = PrivacyScheduler.class.getMethod("createReport").getAnnotation(Scheduled.class);
        assertThat(schedule.zone()).isEqualTo("Asia/Seoul");
        CronExpression cron = CronExpression.parse(schedule.cron());
        ZonedDateTime next = ZonedDateTime.of(2026, 12, 28, 0, 0, 0, 0, PrivacyPolicy.KST);
        for (DayOfWeek day : List.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY, DayOfWeek.MONDAY)) {
            next = cron.next(next);
            assertThat(next).isNotNull();
            assertThat(next.getDayOfWeek()).isEqualTo(day).isIn(QualityReportService.RUN_DAYS);
            assertThat(next.toLocalTime()).isEqualTo(LocalTime.of(3, 30));
        }
    }

    @Test
    void latencyIsReducedToABucket() {
        assertThat(LatencyBucket.of(-1)).isEqualTo(LatencyBucket.UNKNOWN);
        assertThat(LatencyBucket.of(0)).isEqualTo(LatencyBucket.LT_1S);
        assertThat(LatencyBucket.of(1_000)).isEqualTo(LatencyBucket.LT_3S);
        assertThat(LatencyBucket.of(29_999)).isEqualTo(LatencyBucket.LT_30S);
        assertThat(LatencyBucket.of(30_000)).isEqualTo(LatencyBucket.GE_30S);
        assertThat(LatencyBucket.of(Long.MAX_VALUE)).isEqualTo(LatencyBucket.GE_30S);
    }

    @Test
    void routineEditsBecomeTypesOnly() {
        List<RoutineBlock> draft = List.of(block("1", 10, "50"), block("2", 10, "50"), block("3", 10, "50"));

        assertThat(RoutineCorrectionClassifier.classify(draft,
            List.of(block("1", 10, "50.0"), block("2", 10, "50"), block("3", 10, "50")))).isEmpty();
        assertThat(RoutineCorrectionClassifier.classify(draft,
            List.of(block("2", 10, "50"), block("1", 10, "50"), block("9", 10, "50"))))
            .containsExactlyInAnyOrder(CorrectionType.EXERCISE_REPLACED, CorrectionType.ORDER_CHANGED);
        assertThat(RoutineCorrectionClassifier.classify(draft, List.of(block("1", 8, null), block("2", 10, "50"))))
            .containsExactlyInAnyOrder(CorrectionType.EXERCISE_REMOVED, CorrectionType.REPS_CHANGED,
                CorrectionType.WEIGHT_CHANGED);

        RoutineBlock extraSet = block("1", 10, "50");
        extraSet.getPrescription().add(set(10, "50"));
        assertThat(RoutineCorrectionClassifier.classify(List.of(block("1", 10, "50")),
            List.of(extraSet, block("2", 10, "50"))))
            .containsExactlyInAnyOrder(CorrectionType.SET_COUNT_CHANGED, CorrectionType.EXERCISE_ADDED);
    }

    @Test
    void aRoutineBuiltByHandIsNotACorrection() {
        assertThat(RoutineCorrectionClassifier.classify(List.of(), List.of(block("1", 10, "50")))).isEmpty();
        assertThat(RoutineCorrectionClassifier.classify(null, List.of(block("1", 10, "50")))).isEmpty();
        assertThat(RoutineCorrectionClassifier.classify(List.of(block("1", 10, "50")), null)).isEmpty();
    }

    private static RoutineBlock block(String exerciseId, int reps, String weight) {
        RoutineBlock block = new RoutineBlock();
        block.setExerciseId(exerciseId);
        block.setPrescription(new ArrayList<>(List.of(set(reps, weight))));
        return block;
    }

    private static Prescription set(int reps, String weight) {
        Prescription set = new Prescription();
        set.setTargetReps(reps);
        set.setTargetWeightKg(weight == null ? null : new BigDecimal(weight));
        set.setTargetRestSec(60);
        return set;
    }
}
