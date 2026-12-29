package com.fitcore.api.domain.trainer.sandbox;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 합성 회원 한 명의 PT 예약과 횟수 원장. 모두 지어낸 자료이고 기준일만으로 정해진다. 시각은 KST 벽시계 값이다.
 *
 * <p>지난 수업은 기준일 전날까지, 앞으로의 예약은 다음 주 월요일부터만 만든다. 지난 수업은 기준일을 뺀 최근 88일 안에 있어 달의
 * 길이와 관계없이 "최근 3개월" 안에 모두 들어간다. 회원마다 시작 시각이 달라 같은 트레이너의 수업이 겹치지 않는다.
 *
 * @param lessons 날짜 순
 * @param events  원장 버전 순. 첫 사건의 버전이 1 이다.
 */
record CoachPtPlan(List<Lesson> lessons, List<Event> events) {
    static final int MEMBERS = 10;
    /** 이번 달 출석률이 가장 낮은 회원. 나머지 회원의 불참은 모두 이번 달 전에 있다. */
    static final int LOWEST_ATTENDANCE = 3;

    private static final int LESSON_MINUTES = 50;
    private static final LocalTime NOON = LocalTime.NOON;

    enum Outcome { COMPLETED, NO_SHOW, UNRECORDED }

    /** @param outcome 지난 수업의 결과. 앞으로의 예약이면 null */
    record Lesson(String id, LocalDate date, LocalTime start, LocalTime end, boolean confirmed, Outcome outcome,
                  LocalDateTime createdAt, LocalDateTime updatedAt) {
        /** 제안이 1, 회원이 수락하면 2. PtAppointmentService 와 같다. */
        long version() {
            return confirmed ? 2 : 1;
        }
    }

    /** @param lesson 등록이면 null */
    record Event(long version, int quantity, int deducted, Lesson lesson, LocalDateTime createdAt) {
        String kind() {
            return lesson == null ? "GRANT" : lesson.outcome().name();
        }
    }

    /** @param beforeLesson 이 순번(0부터, 오래된 순)의 수업 전날 등록한다. */
    private record Grant(int quantity, int beforeLesson) {
    }

    /** @param week 1 이면 다음 주 */
    private record Booking(int week, DayOfWeek day, boolean confirmed) {
    }

    /**
     * @param newest     가장 최근 수업이 며칠 전인지. 그 앞의 수업은 every 일 간격이다.
     * @param noShows    이번 달 전의 가장 최근 수업부터 불참으로 둔다.
     * @param unrecorded 가장 최근 수업부터 결과를 기록하지 않은 채 둔다.
     */
    private record Pattern(int hour, int newest, int every, int lessons, int noShows, int unrecorded,
                           List<Grant> grants, List<Booking> bookings) {
    }

    static CoachPtPlan of(int number, LocalDate baseDate) {
        Pattern pattern = pattern(number);
        List<Lesson> lessons = new ArrayList<>(
            number == LOWEST_ATTENDANCE ? lowestAttendance(pattern, baseDate) : regular(pattern, baseDate));
        List<Event> events = ledger(pattern, lessons);
        LocalDate monday = baseDate.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        for (Booking booking : pattern.bookings()) {
            lessons.add(lesson(pattern.hour(),
                monday.plusWeeks(booking.week() - 1L).with(TemporalAdjusters.nextOrSame(booking.day())),
                booking.confirmed(), null, baseDate.minusDays(2)));
        }
        return new CoachPtPlan(List.copyOf(lessons), events);
    }

    private static Pattern pattern(int number) {
        return switch (number) {
            // 꾸준히 다니며 한 번 연장했다.
            case 1 -> new Pattern(10, 1, 4, 22, 1, 0, List.of(new Grant(20, 0), new Grant(10, 18)),
                List.of(new Booking(1, DayOfWeek.MONDAY, true)));
            // 잔여가 얼마 남지 않았다.
            case 2 -> new Pattern(11, 2, 4, 20, 2, 0, List.of(new Grant(20, 0)),
                List.of(new Booking(1, DayOfWeek.MONDAY, true)));
            // 수업 날짜와 결과는 lowestAttendance 가 정한다.
            case 3 -> new Pattern(14, 0, 7, 10, 3, 1, List.of(new Grant(10, 0)),
                List.of(new Booking(1, DayOfWeek.TUESDAY, false)));
            // 4, 5번은 최근 14일에 수업이 없다.
            case 4 -> new Pattern(15, 16, 7, 8, 1, 0, List.of(new Grant(20, 0)),
                List.of(new Booking(1, DayOfWeek.WEDNESDAY, false)));
            case 5 -> new Pattern(16, 18, 5, 10, 1, 0, List.of(new Grant(10, 0)), List.of());
            // 모두 소진했고 다음 예약이 없다.
            case 6 -> new Pattern(17, 3, 7, 10, 0, 0, List.of(new Grant(10, 0)), List.of());
            // 끝난 수업 둘의 결과를 아직 기록하지 않았다.
            case 7 -> new Pattern(18, 1, 5, 12, 0, 2, List.of(new Grant(20, 0)),
                List.of(new Booking(1, DayOfWeek.THURSDAY, true)));
            // 첫 수업은 등록 전의 체험이라 완료했지만 차감하지 않는다.
            case 8 -> new Pattern(19, 2, 6, 10, 1, 0, List.of(new Grant(30, 1)),
                List.of(new Booking(1, DayOfWeek.TUESDAY, true), new Booking(2, DayOfWeek.TUESDAY, true)));
            case 9 -> new Pattern(20, 4, 3, 15, 1, 0, List.of(new Grant(20, 0)),
                List.of(new Booking(1, DayOfWeek.FRIDAY, true)));
            // 최근 14일에 수업이 없지만 기록을 공유하지 않아 미활동 회원으로 알려지지 않는다.
            case 10 -> new Pattern(13, 20, 7, 4, 1, 0, List.of(new Grant(10, 0)),
                List.of(new Booking(1, DayOfWeek.SATURDAY, false)));
            default -> throw new IllegalArgumentException("Unknown sandbox member.");
        };
    }

    private static List<Lesson> regular(Pattern pattern, LocalDate baseDate) {
        LocalDate monthStart = baseDate.withDayOfMonth(1);
        List<Lesson> newestFirst = new ArrayList<>();
        int noShows = pattern.noShows();
        for (int i = 0; i < pattern.lessons(); i++) {
            LocalDate date = baseDate.minusDays(pattern.newest() + (long) i * pattern.every());
            Outcome outcome = Outcome.COMPLETED;
            if (i < pattern.unrecorded()) {
                outcome = Outcome.UNRECORDED;
            } else if (noShows > 0 && date.isBefore(monthStart)) {
                outcome = Outcome.NO_SHOW;
                noShows--;
            }
            newestFirst.add(past(pattern.hour(), date, outcome));
        }
        return newestFirst.reversed();
    }

    /**
     * 최근 다섯 번이 불참, 완료, 불참, 불참, 미기록이다. 이번 달의 지난 날에 들어가는 만큼만 이번 달에 두고 나머지는 지난달로
     * 넘긴다. 이번 달이 나흘 넘게 지났으면 완료 1, 불참 3 이고, 1일이면 이번 달 기록이 없다. 미래의 수업을 지어내지 않는다.
     */
    private static List<Lesson> lowestAttendance(Pattern pattern, LocalDate baseDate) {
        List<Outcome> recent = List.of(
            Outcome.NO_SHOW, Outcome.COMPLETED, Outcome.NO_SHOW, Outcome.NO_SHOW, Outcome.UNRECORDED);
        int passed = baseDate.getDayOfMonth() - 1;
        int thisMonth = Math.min(recent.size(), passed);
        int gap = Math.max(1, passed / recent.size());
        List<Lesson> newestFirst = new ArrayList<>();
        for (int i = 0; i < pattern.lessons(); i++) {
            int daysAgo = i < thisMonth ? 1 + i * gap : passed + 2 + (i - thisMonth) * pattern.every();
            newestFirst.add(past(pattern.hour(), baseDate.minusDays(daysAgo),
                i < recent.size() ? recent.get(i) : Outcome.COMPLETED));
        }
        return newestFirst.reversed();
    }

    /** 차감은 PtSessionService 와 같다. 완료만 차감하고, 수업이 끝날 때 등록이 없었으면 차감하지 않는다. */
    private static List<Event> ledger(Pattern pattern, List<Lesson> lessons) {
        List<Event> events = new ArrayList<>();
        boolean registered = false;
        for (int i = 0; i < lessons.size(); i++) {
            Lesson lesson = lessons.get(i);
            for (Grant grant : pattern.grants()) {
                if (grant.beforeLesson() == i) {
                    events.add(new Event(events.size() + 1, grant.quantity(), 0, null,
                        lesson.date().minusDays(1).atTime(NOON)));
                    registered = true;
                }
            }
            if (lesson.outcome() != Outcome.UNRECORDED) {
                events.add(new Event(events.size() + 1, 1, registered && lesson.outcome() == Outcome.COMPLETED ? 1 : 0,
                    lesson, lesson.date().atTime(lesson.end()).plusMinutes(5)));
            }
        }
        return List.copyOf(events);
    }

    private static Lesson past(int hour, LocalDate date, Outcome outcome) {
        return lesson(hour, date, true, outcome, date.minusDays(7));
    }

    private static Lesson lesson(int hour, LocalDate date, boolean confirmed, Outcome outcome, LocalDate proposed) {
        LocalTime start = LocalTime.of(hour, 0);
        LocalDateTime createdAt = proposed.atTime(NOON);
        return new Lesson(UUID.randomUUID().toString(), date, start, start.plusMinutes(LESSON_MINUTES), confirmed, outcome,
            createdAt, confirmed ? createdAt.plusDays(1) : createdAt);
    }
}
