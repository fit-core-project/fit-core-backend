package com.fitcore.api.domain.trainer.sessions;

import java.math.BigDecimal;
import java.util.List;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 요청·응답 모양. Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 toString 을 모두 가린다.
 *
 * <p>요청의 숫자와 선택지는 BigDecimal 과 문자열로 받는다. 정수나 enum 으로 받으면 Jackson 이 1.5 를 1 로 자르고 0 을 첫 번째
 * 선택지로 바꿔 받아들인다.
 */
public final class PtSessionDtos {
    private static final String REDACTED = "[redacted]";
    private static final String UUID_PATTERN = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final int VERSION_DIGITS = 15;
    private static final int QUANTITY_DIGITS = 9;

    private PtSessionDtos() {
    }

    public record GrantRequest(
        @NotNull @PositiveOrZero @Digits(integer = VERSION_DIGITS, fraction = 0) BigDecimal version,
        @NotNull @Pattern(regexp = UUID_PATTERN) String requestId,
        @NotNull @Positive @Digits(integer = QUANTITY_DIGITS, fraction = 0) BigDecimal quantity
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record OutcomeRequest(
        @NotNull @PositiveOrZero @Digits(integer = VERSION_DIGITS, fraction = 0) BigDecimal version,
        @NotNull @Pattern(regexp = UUID_PATTERN) String requestId,
        @NotNull @PositiveOrZero @Digits(integer = VERSION_DIGITS, fraction = 0) BigDecimal appointmentVersion,
        @NotNull @Pattern(regexp = "COMPLETED|NO_SHOW") String outcome
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record ReversalRequest(
        @NotNull @PositiveOrZero @Digits(integer = VERSION_DIGITS, fraction = 0) BigDecimal version,
        @NotNull @Pattern(regexp = UUID_PATTERN) String requestId,
        @NotNull @Pattern(regexp = UUID_PATTERN) String eventId,
        @NotNull @Pattern(regexp = "ENTRY_ERROR|WRONG_OUTCOME|DUPLICATE") String reason
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** V24 의 예약 응답과 같은 모양. */
    public record AppointmentView(
        String id, String linkId, String date, String startTime, String endTime, String status, long version
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** registered 와 remaining 은 유효한 등록이 없으면 null(미등록). 0(소진)과 다르다. */
    public record Summary(
        long version, Long registered, long completed, long deducted, Long remaining,
        long futureConfirmed, long weekConfirmed, long weekPending,
        AppointmentView nextAppointment, List<AppointmentView> unprocessed, int unprocessedCount
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record SessionEvent(
        String id, String kind, String appointmentId, String reversesId, int quantity, int deducted, String reason,
        String createdAt
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record History(List<SessionEvent> items, boolean hasNext) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }
}
