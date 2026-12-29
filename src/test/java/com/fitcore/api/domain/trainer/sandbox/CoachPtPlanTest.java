package com.fitcore.api.domain.trainer.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fitcore.api.domain.trainer.sandbox.CoachPtPlan.Event;
import com.fitcore.api.domain.trainer.sandbox.CoachPtPlan.Lesson;
import com.fitcore.api.domain.trainer.sandbox.CoachPtPlan.Outcome;

/** 월초, 월말, 윤년을 포함해 어느 날 넣어도 지켜져야 하는 것. DB 없이 계획만 본다. */
class CoachPtPlanTest {
    private static final LocalDate FIRST = LocalDate.of(2026, 1, 1);
    private static final LocalDate LAST = LocalDate.of(2028, 12, 31);

    @ParameterizedTest
    @CsvSource({
        // 회원, 등록, 완료, 불참, 미기록, 차감, 앞으로 확정, 수락 대기
        "1, 30, 21, 1, 0, 21, 1, 0", "2, 20, 18, 2, 0, 18, 1, 0", "3, 10, 6, 3, 1, 6, 0, 1", "4, 20, 7, 1, 0, 7, 0, 1",
        "5, 10, 9, 1, 0, 9, 0, 0", "6, 10, 10, 0, 0, 10, 0, 0", "7, 20, 10, 0, 2, 10, 1, 0", "8, 30, 9, 1, 0, 8, 2, 0",
        "9, 20, 14, 1, 0, 14, 1, 0", "10, 10, 3, 1, 0, 3, 0, 1"})
    void theTotalsAreTheSameOnEveryBaseDate(int number, int registered, int completed, int noShow, int unrecorded,
                                            int deducted, int confirmed, int pending) {
        everyDay(date -> {
            CoachPtPlan plan = CoachPtPlan.of(number, date);
            assertThat(plan.events().stream().filter(event -> event.lesson() == null).mapToInt(Event::quantity).sum())
                .isEqualTo(registered);
            assertThat(plan.events().stream().mapToInt(Event::deducted).sum()).isEqualTo(deducted);
            assertThat(count(plan, Outcome.COMPLETED)).isEqualTo(completed);
            assertThat(count(plan, Outcome.NO_SHOW)).isEqualTo(noShow);
            assertThat(count(plan, Outcome.UNRECORDED)).isEqualTo(unrecorded);
            assertThat(plan.lessons().stream().filter(lesson -> lesson.outcome() == null && lesson.confirmed()))
                .hasSize(confirmed);
            assertThat(plan.lessons().stream().filter(lesson -> !lesson.confirmed())).hasSize(pending);
        });
    }

    @Test
    void nothingIsRecordedInTheFutureAndTheTrainerIsNeverDoubleBooked() {
        everyDay(date -> {
            Set<String> hours = new HashSet<>();
            for (CoachPtPlan plan : plans(date).values()) {
                for (Lesson lesson : plan.lessons()) {
                    // 모든 수업이 정시에 시작해 50분이므로 시작 시각이 다르면 겹치지 않는다.
                    assertThat(lesson.start().getMinute()).isZero();
                    assertThat(lesson.end()).isEqualTo(lesson.start().plusMinutes(50));
                    assertThat(hours.add(lesson.date() + " " + lesson.start())).isTrue();
                    assertThat(lesson.createdAt()).isBeforeOrEqualTo(lesson.updatedAt());
                    assertThat(lesson.updatedAt()).isBefore(date.atStartOfDay())
                        .isBefore(lesson.date().atTime(lesson.start()));
                    if (lesson.outcome() == null) {
                        assertThat(lesson.date()).isAfter(date);
                    } else {
                        assertThat(lesson.confirmed()).isTrue();
                        // CoachRosterTools 의 최근 3개월과 같은 시작일
                        assertThat(lesson.date()).isBefore(date).isAfterOrEqualTo(date.minusMonths(3).plusDays(1));
                    }
                }
                assertThat(plan.events()).allMatch(event -> event.createdAt().isBefore(date.atStartOfDay()));
            }
        });
    }

    /** PtSessionService 로 하나씩 기록했어도 같은 원장이 되어야 한다. */
    @Test
    void theLedgerIsOneTheServiceCouldHaveWritten() {
        everyDay(date -> plans(date).values().forEach(plan -> {
            int remaining = 0;
            boolean registered = false;
            Event before = null;
            Set<String> recorded = new HashSet<>();
            for (Event event : plan.events()) {
                assertThat(event.version()).isEqualTo(before == null ? 1 : before.version() + 1);
                if (before != null) assertThat(event.createdAt()).isAfter(before.createdAt());
                if (event.lesson() == null) {
                    assertThat(event.kind()).isEqualTo("GRANT");
                    remaining += event.quantity();
                    registered = true;
                } else {
                    Lesson lesson = event.lesson();
                    assertThat(event.kind()).isEqualTo(lesson.outcome().name());
                    assertThat(event.createdAt()).isAfter(lesson.date().atTime(lesson.end()));
                    assertThat(recorded.add(lesson.id())).isTrue();
                    boolean charged = registered && lesson.outcome() == Outcome.COMPLETED;
                    assertThat(event.deducted()).isEqualTo(charged ? 1 : 0);
                    if (charged) assertThat(remaining).as("A charge needs a remaining lesson").isPositive();
                    remaining -= event.deducted();
                }
                before = event;
            }
        }));
    }

    @Test
    void memberThreeAlwaysHasTheLowestAttendanceOfTheMonthOnceTheMonthHasARecord() {
        everyDay(date -> {
            Map<Integer, CoachPtPlan> plans = plans(date);
            int passed = date.getDayOfMonth() - 1;
            List<Outcome> third = thisMonth(plans.get(3), date);
            assertThat(third).hasSize(Math.min(5, passed));
            assertThat(third.stream().filter(Outcome.COMPLETED::equals)).hasSize(passed >= 2 ? 1 : 0);
            assertThat(third.stream().filter(Outcome.NO_SHOW::equals)).hasSize(Math.min(3, passed < 2 ? passed : passed - 1));
            assertThat(third.stream().filter(Outcome.UNRECORDED::equals)).hasSize(passed >= 5 ? 1 : 0);
            plans.forEach((number, plan) -> {
                if (number != 3) assertThat(thisMonth(plan, date)).doesNotContain(Outcome.NO_SHOW);
            });
        });
    }

    /** 최근 14일은 오늘을 포함한다. 불참만 있으면 활동으로 보지 않는다. */
    @Test
    void onlyMembersFourFiveAndTenHadNoLessonInTheLastFourteenDays() {
        everyDay(date -> plans(date).forEach((number, plan) -> {
            List<Outcome> recent = plan.lessons().stream()
                .filter(lesson -> lesson.outcome() != null && !lesson.date().isBefore(date.minusDays(13)))
                .map(Lesson::outcome).toList();
            if (Set.of(4, 5, 10).contains(number)) {
                assertThat(recent).isEmpty();
            } else {
                assertThat(recent).as("Member " + number).containsAnyOf(Outcome.COMPLETED, Outcome.UNRECORDED);
            }
        }));
    }

    @Test
    void nextWeekHasTheAgreedSlotsAndLeavesFiveAndSixUnscheduled() {
        everyDay(date -> {
            LocalDate monday = date.minusDays(date.getDayOfWeek().getValue() - 1L).plusWeeks(1);
            assertThat(monday.getDayOfWeek()).isEqualTo(DayOfWeek.MONDAY);
            Map<Integer, String> slots = new TreeMap<>();
            plans(date).forEach((number, plan) -> plan.lessons().stream()
                .filter(lesson -> !lesson.date().isBefore(monday) && lesson.date().isBefore(monday.plusWeeks(1)))
                .forEach(lesson -> slots.merge(number, lesson.date().getDayOfWeek() + " " + lesson.start() + " "
                    + lesson.confirmed(), (a, b) -> a + b)));
            assertThat(slots).isEqualTo(Map.of(1, "MONDAY 10:00 true", 2, "MONDAY 11:00 true", 3, "TUESDAY 14:00 false",
                4, "WEDNESDAY 15:00 false", 7, "THURSDAY 18:00 true", 8, "TUESDAY 19:00 true", 9, "FRIDAY 20:00 true",
                10, "SATURDAY 13:00 false"));
        });
    }

    @Test
    void anUnknownMemberHasNoPlan() {
        for (int number : new int[] {0, 11}) {
            assertThatThrownBy(() -> CoachPtPlan.of(number, FIRST)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static void everyDay(Consumer<LocalDate> check) {
        FIRST.datesUntil(LAST.plusDays(1)).forEach(check);
    }

    private static Map<Integer, CoachPtPlan> plans(LocalDate date) {
        Map<Integer, CoachPtPlan> plans = new TreeMap<>();
        IntStream.rangeClosed(1, 10).forEach(number -> plans.put(number, CoachPtPlan.of(number, date)));
        return plans;
    }

    private static long count(CoachPtPlan plan, Outcome outcome) {
        return plan.lessons().stream().filter(lesson -> lesson.outcome() == outcome).count();
    }

    private static List<Outcome> thisMonth(CoachPtPlan plan, LocalDate date) {
        return plan.lessons().stream()
            .filter(lesson -> lesson.outcome() != null && !lesson.date().isBefore(date.withDayOfMonth(1)))
            .map(Lesson::outcome).toList();
    }
}
