package com.fitcore.api.domain.trainer.coaching;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;

/** 날짜는 KST, 시각은 UTC 로 다룬다. */
final class CoachingTime {
    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private CoachingTime() {
    }

    static LocalDate today() {
        return LocalDate.now(KST);
    }

    static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    static String iso(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC).toString();
    }

    static LocalDate kstDate(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC).atZone(KST).toLocalDate();
    }

    static LocalDate monday(LocalDate date) {
        return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }
}
