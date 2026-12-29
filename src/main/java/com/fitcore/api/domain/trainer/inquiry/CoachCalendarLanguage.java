package com.fitcore.api.domain.trainer.inquiry;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;
import java.util.regex.Pattern;

/** Resolve a single unambiguous appointment date inside the existing two-week calendar only. */
final class CoachCalendarLanguage {
    private CoachCalendarLanguage() {}

    private static final Pattern SCHEDULE = Pattern.compile("(?i)pt|피티|수업|예약|일정|레슨|스케[줄쥴]|타임");
    // An incidental explanation can precede a complete question. Never discard a member,
    // time, selection, action or a second question. The full text passed the scope check first.
    private static final Pattern ASIDE = Pattern.compile(
        "^[가-힣 ]{0,48}(?:깜빡했|까먹었|잊었|잊어버렸|놓쳤|헷갈렸)(?:네요?|어요?|는데|어|다|지|네요|습니다)[,，]\\s*(?=.+)");
    private static final Pattern CONTEXT = Pattern.compile(
        "회원|고객|님|씨|수업|레슨|피티|예약|일정|취소|변경|신청|출석|노쇼|횟수|운동|공유|기록|오늘|내일|어제|모레|주|달|요일|욜|오전|오후|시|기간");
    private static final Pattern DATE = Pattern.compile(
        "(?<![\\da-fA-F./-])(?:(?:(\\d{4})\\s*(?:년|[./-])\\s*)?(\\d{1,2})\\s*(?:월\\s*|[./-]\\s*)"
        + "(\\d{1,2})(?![\\da-fA-F])(?:\\s*일(?!정|요일))?|(\\d{1,2})\\s*일(?=에|날))"
        + "(?:\\s*\\(?([월화수목금토일])(?:요일|욜|(?=\\)))\\)?)?");
    private static final Pattern CONFLICT = Pattern.compile(
        "오늘|어제|모레|내일|[월화수목금토일]요일|[월화수목금토일]욜|(?:이번|저번|지난|다음|담|금|매)\\s*주"
        + "|(?:\\d{1,4}|이번|지난|다음)\\s*[년월주일]|부터|까지|~|[./-]\\s*\\d");

    /** null indicates an unsupported or conflicting calendar request, never a default to today. */
    static String resolve(String text, LocalDate today) {
        if (!SCHEDULE.matcher(text).find()) return text;
        var aside = ASIDE.matcher(text);
        if (aside.find() && !CONTEXT.matcher(aside.group()).find()
            && SCHEDULE.matcher(text.substring(aside.end())).find()) text = text.substring(aside.end());
        var date = DATE.matcher(text);
        if (!date.find()) return text.matches("(?s).*\\d{1,2}\\s*월\\s*\\d{1,2}\\s*[~–-].*") ? null : text;
        var before = text.substring(0, date.start());
        var after = text.substring(date.end());
        if (CONFLICT.matcher(before + " " + after).find()) return null;
        int year = date.group(1) == null ? -1 : Integer.parseInt(date.group(1));
        int month = date.group(2) == null ? -1 : Integer.parseInt(date.group(2));
        int day = Integer.parseInt(date.group(3) == null ? date.group(4) : date.group(3));
        String weekday = date.group(5);
        if (date.find()) return null;
        var start = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        for (int i = 0; i < 14; i++) {
            var candidate = start.plusDays(i);
            if (candidate.getDayOfMonth() != day || year != -1 && year != candidate.getYear()
                || month != -1 && month != candidate.getMonthValue()) continue;
            String name = candidate.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.KOREAN);
            if (weekday != null && !name.startsWith(weekday)) return null;
            return before + (i < 7 ? "이번 주 " : "다음 주 ") + name + after;
        }
        return null;
    }
}
