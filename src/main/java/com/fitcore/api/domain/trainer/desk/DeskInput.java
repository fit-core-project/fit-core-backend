package com.fitcore.api.domain.trainer.desk;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

import com.fitcore.api.domain.trainer.desk.DeskException.Reason;

/** 요청 값 확인. 잘못된 값은 모두 같은 400 이고, 거부한 값을 응답이나 로그에 남기지 않는다. */
final class DeskInput {
    /** 대소문자나 뒤 공백을 구분하지 않는 DB 비교가 다른 표기의 ID 를 같은 행으로 보지 않게 한다. */
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private DeskInput() {
    }

    static boolean isId(String value) {
        return value != null && value.matches(ID);
    }

    static String requestId(String value) {
        String id = value == null ? null : value.toLowerCase(Locale.ROOT);
        if (!isId(id)) throw invalid();
        return id;
    }

    /** JSON 정수만 Integer 나 Long 으로 들어온다. 문자열, 소수, 누락, 범위를 넘는 수는 다른 타입이거나 null 이다. */
    static long version(Object value) {
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        throw invalid();
    }

    static long versionParam(String value) {
        if (value == null || !value.matches("\\d{1,18}")) throw invalid();
        return Long.parseLong(value);
    }

    static int integer(Object value, int min, int max) {
        if (!(value instanceof Integer number) || number < min || number > max) throw invalid();
        return number;
    }

    /** yyyy-MM-dd 만 받는다. LocalDate.parse 만으로는 +12027-01-01 도 통과한다. */
    static LocalDate date(String value) {
        if (value == null || !value.matches("\\d{4}-\\d{2}-\\d{2}")) throw invalid();
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid();
        }
    }

    /** HH:mm 만 받는다. */
    static LocalTime time(String value) {
        if (value == null || !value.matches("([01]\\d|2[0-3]):[0-5]\\d")) throw invalid();
        return LocalTime.parse(value);
    }

    static DeskException invalid() {
        return new DeskException(Reason.INVALID);
    }
}
