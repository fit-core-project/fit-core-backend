package com.fitcore.api.domain.trainer.coaching;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 요청·응답 모양. Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 toString 을 모두 가린다.
 */
public final class CoachingDtos {
    private static final String REDACTED = "[redacted]";
    private static final String UUID_PATTERN = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";

    private CoachingDtos() {
    }

    // 본문 길이는 서비스에서 확인한다. Bean Validation 예외 메시지에는 거부된 값이 들어간다.
    public record CommentRequest(
        @NotNull @Pattern(regexp = UUID_PATTERN) String requestId,
        @Pattern(regexp = UUID_PATTERN) String parentId,
        String body
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record CommentView(
        String commentId, String parentId, String authorRole, boolean mine, String body, boolean deleted, String createdAt
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record ThreadView(String shareId, int commentCount, String lastCommentAt) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record ScheduleRequest(
        @NotNull @Pattern(regexp = UUID_PATTERN) String requestId,
        @NotNull @Pattern(regexp = UUID_PATTERN) String copyId,
        @NotNull @Size(min = 1, max = 28) List<@NotNull LocalDate> plannedDates
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public enum ScheduleAction {
        ACCEPT(CoachingGate.Role.MEMBER, "PROPOSED", "ACCEPTED"),
        DECLINE(CoachingGate.Role.MEMBER, "PROPOSED", "DECLINED"),
        WITHDRAW(CoachingGate.Role.TRAINER, "PROPOSED", "WITHDRAWN"),
        CANCEL(CoachingGate.Role.MEMBER, "ACCEPTED", "CANCELLED");

        final CoachingGate.Role role;
        final String from;
        final String result;

        ScheduleAction(CoachingGate.Role role, String from, String result) {
            this.role = role;
            this.from = from;
            this.result = result;
        }
    }

    public record DecisionRequest(@NotNull ScheduleAction action, @NotNull @AssertTrue Boolean confirmed) {
    }

    public record CopyView(String copyId, String title) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 회원 본인에게만 채운다. rate 는 지난 계획일이 없으면 null. */
    public record Adherence(int dueDays, int doneDays, Double rate) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record ScheduleView(
        String scheduleId, String copyId, String status, List<String> plannedDates, String createdAt, Adherence adherence
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record ScheduleBoard(boolean available, List<CopyView> copies, List<ScheduleView> schedules) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record NoticeView(
        String noticeId, String linkId, String kind, String targetId, String createdAt, boolean read
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record NoticeList(int unread, List<NoticeView> items) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record CheckInRequest(
        @NotNull @Min(1) @Max(5) Integer energy,
        @NotNull @Min(1) @Max(5) Integer sleepQuality,
        @NotNull @Min(1) @Max(5) Integer soreness,
        @NotNull @AssertTrue Boolean confirmed
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record CheckInView(String date, int energy, int sleepQuality, int soreness) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 측정값이 없는 항목은 null. 0 으로 채우지 않는다. */
    public record WeeklyReport(
        String weekStart, String weekEnd, boolean inProgress,
        int completedDays, int validSets, BigDecimal volumeKg,
        int plannedDays, int dueDays, int doneDays, Double adherenceRate,
        int checkInDays, Double avgEnergy, Double avgSleepQuality, Double avgSoreness
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }
}
