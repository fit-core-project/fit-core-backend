package com.fitcore.api.domain.trainer.inquiry;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 회원 질문 하나의 답. 날짜는 KST 이고 from 과 to 를 모두 포함한다. 회원·공유·예약의 식별자는 담지 않는다.
 *
 * <p>available 이 false 면 계산하지 못한 것이지 0 이 아니다. 이때 숫자는 모두 null 이고 reason 에 이유가 있다.
 * dates 는 답의 근거가 된 날이고 evidenceDays 는 그 수다.
 */
public record CoachInsight(
    Topic topic,
    String from,
    String to,
    String source,
    boolean available,
    int evidenceDays,
    List<String> dates,
    Integer confirmed,
    Integer pending,
    Integer deficitKcal,
    String reason) {

    public enum Topic {
        WORKOUT_DATES,
        PT_NEXT_WEEK,
        ENERGY_DEFICIT;

        /** 받은 값은 오류에 넣지 않는다. 자유 입력이 응답이나 로그에 남지 않게 한다. */
        static Topic of(String value) {
            return Arrays.stream(values()).filter(topic -> topic.name().equals(value)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT_VALUE));
        }
    }

    static CoachInsight workouts(LocalDate from, LocalDate to, String source, Collection<LocalDate> dates) {
        List<String> days = days(dates);
        return new CoachInsight(Topic.WORKOUT_DATES, from.toString(), to.toString(), source, true, days.size(), days,
            null, null, null, null);
    }

    static CoachInsight appointments(LocalDate from, LocalDate to, String source, Collection<LocalDate> dates,
                                     int confirmed, int pending) {
        List<String> days = days(dates);
        return new CoachInsight(Topic.PT_NEXT_WEEK, from.toString(), to.toString(), source, true, days.size(), days,
            confirmed, pending, null, null);
    }

    /** deficitKcal 은 dates 의 날만 더한 값이다. 양수가 적자, 음수가 초과 섭취다. 하루치 원본 값은 담지 않는다. */
    static CoachInsight energy(LocalDate from, LocalDate to, String source, Collection<LocalDate> dates, int deficitKcal) {
        List<String> days = days(dates);
        return new CoachInsight(Topic.ENERGY_DEFICIT, from.toString(), to.toString(), source, true, days.size(), days,
            null, null, deficitKcal, null);
    }

    static CoachInsight unavailable(Topic topic, LocalDate from, LocalDate to, String source, String reason) {
        return new CoachInsight(topic, from.toString(), to.toString(), source, false, 0, List.of(),
            null, null, null, reason);
    }

    private static List<String> days(Collection<LocalDate> dates) {
        return dates.stream().distinct().sorted().map(LocalDate::toString).toList();
    }
}
