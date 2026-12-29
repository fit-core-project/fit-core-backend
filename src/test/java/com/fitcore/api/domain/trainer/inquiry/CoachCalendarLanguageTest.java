package com.fitcore.api.domain.trainer.inquiry;

import java.time.LocalDate;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class CoachCalendarLanguageTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 29);

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        바빠서 잊어버렸는데, 12/31 수업 몇 시야?|이번 주 목요일
        2026-12-28 PT 일정|이번 주 월요일
        12월 29일 화요일 레슨|이번 주 화요일
        2027년 1월 1일 수업|이번 주 금요일
        1/4에 누가 예약했지?|다음 주 월요일
        7일에 PT 누가 와?|다음 주 목요일
        1월 10일(일) 레슨|다음 주 일요일
        """)
    void calendar(String question, String date) {
        assertThat(CoachCalendarLanguage.resolve(question, TODAY)).startsWith(date);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-01-01 PT", "2027년 2월 31일 PT", "1월 5일 일요일 수업", "1/4와 1/6 일정",
        "12/27 일정", "1월 11일 일정", "1월 1~3일 수업", "내일 1/2 PT", "다음 주 1월 9일 수업"})
    void rejectConflict(String question) {
        assertThat(CoachCalendarLanguage.resolve(question, TODAY)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"최근 14일 운동기록", "오늘 PT 일정", "이번 주 레슨", "PT 몇 회 남았어?",
        "회원 이름을 잊었는데, 다음 주 수업", "오늘 깜빡했네요, 다음 주 PT 일정",
        "PT 어때? fbbda712-18ac-4fa1-a631-73d42d76a8d2"})
    void untouched(String question) {
        assertThat(CoachCalendarLanguage.resolve(question, TODAY)).isEqualTo(question);
    }
}
