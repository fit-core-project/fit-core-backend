package com.fitcore.api.domain.trainer.coaching;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.fitcore.api.domain.trainer.coaching.CoachingAdherence.PlannedDay;
import com.fitcore.api.domain.trainer.coaching.CoachingAdherence.Workout;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.Adherence;

/** DB 없이 확인하는 규칙: 기본 OFF, KST 날짜 경계, 수행률 분모, 로그 가림. */
class TrainerCoachingUnitTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);
    private static final LocalDateTime ACCEPTED = LocalDateTime.of(2026, 12, 27, 3, 0);

    @Test
    void nothingIsRegisteredUnlessTheFlagIsExplicitlyTrue() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(
            CoachingController.class, CoachingGate.class, CoachingCommentService.class, CoachingScheduleService.class,
            CoachingNoticeService.class, CoachingReportService.class, CoachingAdherence.class);
        runner.run(context -> assertNoCoachingBeans(context));
        runner.withPropertyValues("fit.trainer.enabled=false").run(context -> assertNoCoachingBeans(context));
    }

    private static void assertNoCoachingBeans(org.springframework.context.ApplicationContext context) {
        assertThat(Arrays.stream(context.getBeanDefinitionNames()).filter(name -> name.toLowerCase().contains("coaching")))
            .isEmpty();
    }

    @Test
    void utcTimesMapToKstDatesAndMondayWeeks() {
        assertThat(CoachingTime.kstDate(LocalDateTime.of(2026, 12, 27, 14, 59))).isEqualTo("2026-12-27");
        assertThat(CoachingTime.kstDate(LocalDateTime.of(2026, 12, 27, 15, 0))).isEqualTo("2026-12-28");
        assertThat(CoachingTime.monday(LocalDate.of(2026, 12, 27))).isEqualTo("2026-12-21");
        assertThat(CoachingTime.monday(LocalDate.of(2026, 12, 28))).isEqualTo("2026-12-28");
        assertThat(CoachingTime.iso(ACCEPTED)).isEqualTo("2026-12-27T03:00:00Z");
    }

    @Test
    void adherenceIgnoresRestDaysFutureDaysAndUnfinishedToday() {
        List<PlannedDay> days = List.of(day(28), day(29), day(30), day(31));
        assertThat(CoachingAdherence.of(days, Set.of(done(28)), TODAY)).isEqualTo(new Adherence(2, 1, 0.5));
        assertThat(CoachingAdherence.of(days, Set.of(done(28), done(29), done(30), done(31)), TODAY))
            .isEqualTo(new Adherence(3, 3, 1.0));
        assertThat(CoachingAdherence.of(List.of(day(30), day(31)), Set.of(), TODAY)).isEqualTo(new Adherence(0, 0, null));
        // 다른 루틴으로 한 운동은 이 일정의 수행으로 세지 않는다.
        assertThat(CoachingAdherence.of(List.of(day(28)), Set.of(new Workout("other", LocalDate.of(2026, 12, 28))), TODAY))
            .isEqualTo(new Adherence(1, 0, 0.0));
    }

    @Test
    void daysOutsideTheAcceptedPeriodAreNotCounted() {
        LocalDateTime closed = LocalDateTime.of(2026, 12, 29, 3, 0);
        assertThat(day(26).counts()).isFalse();
        assertThat(day(27).counts()).isTrue();
        assertThat(new PlannedDay("copy", LocalDate.of(2026, 12, 28), ACCEPTED, closed).counts()).isTrue();
        assertThat(new PlannedDay("copy", LocalDate.of(2026, 12, 29), ACCEPTED, closed).counts()).isFalse();
        assertThat(new PlannedDay("copy", LocalDate.of(2026, 12, 28), null, null).counts()).isFalse();
    }

    @Test
    void privateValuesNeverAppearInToString() {
        assertThat(List.of(
            new CoachingDtos.CommentRequest("secret", "secret", "secret"),
            new CoachingDtos.CommentView("secret", null, "MEMBER", true, "secret", false, "secret"),
            new CoachingDtos.ScheduleRequest("secret", "secret", List.of(TODAY)),
            new CoachingDtos.CopyView("secret", "secret"),
            new CoachingDtos.CheckInView("2026-12-30", 1, 2, 3),
            new CoachingDtos.CheckInRequest(1, 2, 3, true),
            new CoachingDtos.NoticeView("secret", "secret", "COMMENT", "secret", "secret", false),
            new CoachingGate.Party("secret", "secret", "secret", "secret", CoachingGate.Role.MEMBER),
            new AcceptedCopies.Copy("secret", "secret")
        ).toString()).doesNotContain("secret").doesNotContain("2026-12-30");
    }

    private static PlannedDay day(int dayOfMonth) {
        return new PlannedDay("copy", LocalDate.of(2026, 12, dayOfMonth), ACCEPTED, null);
    }

    private static Workout done(int dayOfMonth) {
        return new Workout("copy", LocalDate.of(2026, 12, dayOfMonth));
    }
}
