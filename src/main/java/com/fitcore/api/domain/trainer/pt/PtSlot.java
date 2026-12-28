package com.fitcore.api.domain.trainer.pt;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 하루 안의 [start, end). 서버나 브라우저 시간대와 관계없이 KST 벽시계 값이다. */
record PtSlot(LocalDate date, LocalTime start, LocalTime end) {
    static PtSlot parse(String date, String startTime, String endTime) {
        PtSlot slot = new PtSlot(parseDate(date), parseTime(startTime), parseTime(endTime));
        if (!slot.start.isBefore(slot.end)) throw badRequest();
        return slot;
    }

    /** yyyy-MM-dd 만 받는다. LocalDate.parse 만으로는 +12027-01-01 도 통과한다. */
    static LocalDate parseDate(String value) {
        if (value == null || !value.matches("\\d{4}-\\d{2}-\\d{2}")) throw badRequest();
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw badRequest();
        }
    }

    /** HH:mm 만 받는다. LocalTime.parse 만으로는 초가 붙은 값도 통과한다. */
    private static LocalTime parseTime(String value) {
        if (value == null || !value.matches("([01]\\d|2[0-3]):[0-5]\\d")) throw badRequest();
        return LocalTime.parse(value);
    }

    /** @param now KST 벽시계 시각 */
    boolean inFuture(LocalDateTime now) {
        return date.atTime(start).isAfter(now);
    }

    /** 끝 시각은 수업에 포함되지 않으므로 정각이면 이미 끝난 것이다. */
    boolean ended(LocalDateTime now) {
        return !date.atTime(end).isAfter(now);
    }

    private static ResponseStatusException badRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
