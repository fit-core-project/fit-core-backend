package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;

/** 모델의 도구를 질문의 절과 맞추는 규칙. 질문은 모두 만든 것이고 오늘은 2026-12-29 화요일이다. */
class CoachToolPeriodsTest {
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 29);

    /** "AGENDA:NEXT_WEEK PT_BALANCE" 처럼 적는다. 기간이 없으면 모델이 비운 것이다. */
    private static List<CoachIntentPlanner.Tool> tools(String text) {
        return Arrays.stream(text.trim().split(" ")).map(each -> each.split(":"))
            .map(each -> new CoachIntentPlanner.Tool(Subject.of(each[0]), each.length == 1 ? null : When.of(each[1]))).toList();
    }

    private static String plan(String question, String tools, String topic, String period, LocalDate today) {
        Subject last = topic == null ? null : Subject.of(topic);
        When lastPeriod = period == null ? null : When.of(period);
        assertThat(CoachLexemes.read(question)).as("읽을 수 있는 질문: " + question).isNotEmpty();
        var plan = CoachToolPeriods.plan(question, today, tools(tools), CoachIntent.read(question, true, last, lastPeriod),
            last, lastPeriod, true);
        if (plan.refusal() != null) {
            assertThat(plan.steps()).isEmpty();
            return plan.refusal().name();
        }
        return plan.steps().stream().map(step -> step.subject().name() + ":" + step.period().name())
            .collect(Collectors.joining(" "));
    }

    private static String plan(String question, String tools) {
        return plan(question, tools, null, null, TUESDAY);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 달 출석률이랑 다음 주 PT 일정 알려줘       | ATTENDANCE:THIS_MONTH AGENDA:NEXT_WEEK
        이번달출석률이랑다음주피티일정알려줘             | ATTENDANCE:THIS_MONTH AGENDA:NEXT_WEEK
        이번 달 출석률과 지난달 운동한 날              | ATTENDANCE:THIS_MONTH WORKOUT_DATES:LAST_MONTH
        이번 달 출석률 알려주고 다음 주 일정도 보여줘     | ATTENDANCE:THIS_MONTH AGENDA:NEXT_WEEK
        지난달 출석률, 이번 주 단백질, 다음 주 일정       | ATTENDANCE:LAST_MONTH PROTEIN_GOAL:THIS_WEEK AGENDA:NEXT_WEEK
        이번 주 일정하고 다음 주 일정 알려줘            | AGENDA:THIS_WEEK AGENDA:NEXT_WEEK
        이번 달이랑 지난달 출석률 비교               | ATTENDANCE:THIS_MONTH ATTENDANCE:LAST_MONTH
        출석률은 지난달, 벤치 추이는 이번 달           | ATTENDANCE:LAST_MONTH BENCH_TREND:THIS_MONTH
        출석률은 지난달 벤치 추이는 이번 달            | ATTENDANCE:LAST_MONTH BENCH_TREND:THIS_MONTH
        다음 주 월요일이랑 수요일 일정 알려줘           | AGENDA:NEXT_WEEK_MON AGENDA:NEXT_WEEK_WED
        이번 주 금요일 일정이랑 다음 주 월요일 일정       | AGENDA:THIS_WEEK_FRI AGENDA:NEXT_WEEK_MON
        이번 달 출석률이랑 벤치 추이 알려줘            | ATTENDANCE:THIS_MONTH BENCH_TREND:THIS_MONTH
        출석률이랑 벤치 추이 지난달로 알려줘            | ATTENDANCE:LAST_MONTH BENCH_TREND:LAST_MONTH
        """)
    void eachToolTakesThePeriodOfItsOwnClause(String question, String expected) {
        assertThat(plan(question, expected)).isEqualTo(expected);
        // 모델이 기간을 비웠으면 질문의 기간으로 채운다. 같은 조회가 둘이면 하나는 기간이 있어야 구분된다.
        String empty = Arrays.stream(expected.split(" ")).map(each -> each.split(":")[0]).collect(Collectors.joining(" "));
        if (Arrays.stream(empty.split(" ")).distinct().count() == expected.split(" ").length) {
            assertThat(plan(question, empty)).isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        피티 잔여 횟수 그리고 이번 달 출석률      | PT_BALANCE ATTENDANCE               | PT_BALANCE:TODAY ATTENDANCE:THIS_MONTH
        지난달 출석률이랑 남은 횟수             | ATTENDANCE PT_BALANCE:TODAY         | ATTENDANCE:LAST_MONTH PT_BALANCE:TODAY
        다음 주 일정이랑 남은 횟수             | AGENDA PT_BALANCE:NEXT_WEEK         | AGENDA:NEXT_WEEK PT_BALANCE:TODAY
        오늘 남은 칼로리랑 남은 횟수            | CALORIE_DEFICIT PT_BALANCE          | CALORIE_DEFICIT:TODAY PT_BALANCE:TODAY
        이번 주 남은 일정이랑 남은 횟수          | AGENDA PT_BALANCE                   | AGENDA:THIS_WEEK PT_BALANCE:TODAY
        """)
    void theRemainingCountIsAlwaysCurrentAndIsNotFoodOrAnAppointment(String question, String tools, String expected) {
        assertThat(plan(question, tools)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        출석률이랑 벤치 추이 알려줘              | ATTENDANCE BENCH_TREND                    | ATTENDANCE:THIS_MONTH BENCH_TREND:LAST_3_MONTHS
        오늘 일정 알려주고 벤치 추이도 알려줘       | AGENDA:TODAY BENCH_TREND                  | AGENDA:TODAY BENCH_TREND:LAST_3_MONTHS
        지난달 출석률 알려주고 운동한 날도 알려줘     | ATTENDANCE:LAST_MONTH WORKOUT_DATES        | ATTENDANCE:LAST_MONTH WORKOUT_DATES:LAST_MONTH
        다음 주 일정이랑 벤치 추이 알려줘          | AGENDA:NEXT_WEEK BENCH_TREND:LAST_3_MONTHS | AGENDA:NEXT_WEEK BENCH_TREND:LAST_3_MONTHS
        """)
    void theUsualPeriodIsUsedOnlyWhereTheQuestionLeavesItOpen(String question, String tools, String expected) {
        assertThat(plan(question, tools)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 달 출석률이랑 다음 주 일정        | ATTENDANCE:LAST_MONTH AGENDA:NEXT_WEEK          | PERIOD
        이번 달 출석률이랑 지난달 운동한 날     | ATTENDANCE:LAST_MONTH WORKOUT_DATES:THIS_MONTH  | PERIOD
        이번 달 출석률이랑 벤치 추이          | ATTENDANCE:THIS_MONTH BENCH_TREND:LAST_3_MONTHS | PERIOD
        지난달 출석률 알려주고 운동한 날도      | ATTENDANCE:LAST_MONTH WORKOUT_DATES:THIS_MONTH  | PERIOD
        잔여 횟수 그리고 이번 달 출석률        | PT_BALANCE:THIS_MONTH ATTENDANCE:TODAY          | PERIOD
        지난달 남은 횟수랑 이번 달 출석률       | PT_BALANCE ATTENDANCE:THIS_MONTH                | PERIOD
        지난주 출석률이랑 이번 주 일정         | ATTENDANCE:THIS_MONTH AGENDA:THIS_WEEK          | PERIOD
        월요일 일정이랑 이번 달 출석률         | AGENDA:NEXT_WEEK_MON ATTENDANCE:THIS_MONTH      | PERIOD
        이번 주 월요일부터 수요일까지 일정이랑 출석률 | AGENDA:THIS_WEEK_MON ATTENDANCE              | PERIOD
        이번 달 출석률이랑 다음 주 일정        | ATTENDANCE:THIS_MONTH BODY_TREND                | SUBJECT
        출석률이랑 단백질이랑 다음 주 일정      | ATTENDANCE AGENDA:NEXT_WEEK                     | SUBJECT
        이번 달 출석률이랑 다음 주 일정        | ATTENDANCE AGENDA:NEXT_WEEK PT_BALANCE          | SUBJECT
        출석률 말고 남은 횟수랑 다음 주 일정     | ATTENDANCE AGENDA:NEXT_WEEK                     | SUBJECT
        """)
    void anUnrequestedSwappedOrMissingRequestIsRefused(String question, String tools, String refusal) {
        assertThat(plan(question, tools)).isEqualTo(refusal);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        수업은 다음 주 출석률은 지난달                    | AGENDA:NEXT_WEEK ATTENDANCE:LAST_MONTH          | same
        이번 달 출석률 알려줘. 지난달은?                  | ATTENDANCE:THIS_MONTH ATTENDANCE:LAST_MONTH     | same
        이번 달 출석률이랑 지난달                        | ATTENDANCE:THIS_MONTH ATTENDANCE:LAST_MONTH     | same
        이번달출석률알려주고지난달체중변화도알려줘             | ATTENDANCE:THIS_MONTH BODY_TREND:LAST_MONTH     | same
        최근 3개월 벤치 추이랑 최근 2주 운동한 날            | BENCH_TREND:LAST_3_MONTHS WORKOUT_DATES:LAST_14_DAYS | same
        벤치 추이랑 정체인지 알려줘                       | BENCH_TREND PLATEAU                             | BENCH_TREND:LAST_3_MONTHS PLATEAU:LAST_3_MONTHS
        벤치 추이랑 이번 주 단백질                       | BENCH_TREND PROTEIN_GOAL:THIS_WEEK              | BENCH_TREND:LAST_3_MONTHS PROTEIN_GOAL:THIS_WEEK
        벤치추이랑이번주단백질                            | BENCH_TREND PROTEIN_GOAL:THIS_WEEK              | BENCH_TREND:LAST_3_MONTHS PROTEIN_GOAL:THIS_WEEK
        지난달 벤치 추이랑 단백질                         | BENCH_TREND PROTEIN_GOAL                        | BENCH_TREND:LAST_MONTH PROTEIN_GOAL:LAST_MONTH
        남은 횟수 알려주고 다음 수업 언제야                  | PT_BALANCE AGENDA                              | PT_BALANCE:TODAY AGENDA:THIS_WEEK
        다음 주 일정이랑 이번 달 출석률 그리고 벤치 추이         | AGENDA ATTENDANCE BENCH_TREND                   | AGENDA:NEXT_WEEK ATTENDANCE:THIS_MONTH BENCH_TREND:THIS_MONTH
        이 회원 이번 달 출석률이랑 지난달 출석률 가장 낮은 회원    | ATTENDANCE:THIS_MONTH LOW_ATTENDANCE:LAST_MONTH | same
        이 회원 이번 달 출석률이랑 지난달 출석률 가장 낮은 회원    | ATTENDANCE:LAST_MONTH LOW_ATTENDANCE:THIS_MONTH | PERIOD
        이번 달 출석률이랑 지난달 운동한 날이랑 다음 주 일정이랑 남은 횟수 | ATTENDANCE WORKOUT_DATES AGENDA        | SUBJECT
        """)
    void ellipsisListsAndMixedAudiencesKeepTheirPairs(String question, String tools, String expected) {
        assertThat(plan(question, tools)).isEqualTo(expected.equals("same") ? tools : expected);
    }

    @Test
    void theAudienceComesFromTheClause() {
        String question = "이 회원 이번 달 출석률이랑 지난달 출석률 가장 낮은 회원";
        var plan = CoachToolPeriods.plan(question, TUESDAY, tools("ATTENDANCE LOW_ATTENDANCE"),
            CoachIntent.read(question, true, null, null), null, null, true);
        assertThat(plan.steps()).extracting(CoachToolPeriods.Step::who)
            .containsExactly(CoachIntent.Who.ONE, CoachIntent.Who.EVERYONE);
    }

    /** 나눌 자리가 많은 가장 긴 질문도 금방 끝나야 한다. */
    @Test
    void theLongestQuestionIsReadInBoundedTime() {
        String question = "이번 달 출석률이랑 결과와 최고 기록과 ".repeat(20).substring(0, 300).strip();
        plan("이번 달 출석률이랑 다음 주 일정", "ATTENDANCE AGENDA");
        assertTimeout(Duration.ofSeconds(5), () -> CoachToolPeriods.plan(question, TUESDAY, tools("ATTENDANCE AGENDA"),
            CoachIntent.read(question, true, null, null), null, null, true));
    }

    @Test
    void tomorrowIsADayOfTheKoreanWeekEvenOverSunday() {
        assertThat(plan("오늘 일정이랑 내일 일정", "AGENDA:TODAY AGENDA")).isEqualTo("AGENDA:TODAY AGENDA:THIS_WEEK_WED");
        assertThat(plan("오늘 일정이랑 내일 일정", "AGENDA:TODAY AGENDA", null, null, LocalDate.of(2027, 1, 3)))
            .isEqualTo("AGENDA:TODAY AGENDA:NEXT_WEEK_MON");
        assertThat(plan("오늘 일정이랑 내일 일정", "AGENDA:TODAY AGENDA:THIS_WEEK")).isEqualTo("PERIOD");
    }

    @Test
    void aFollowUpKeepsTheLastSubjectAndWeek() {
        assertThat(plan("그럼 이번 달이랑 지난달은?", "ATTENDANCE:THIS_MONTH ATTENDANCE:LAST_MONTH", "ATTENDANCE", "TODAY", TUESDAY))
            .isEqualTo("ATTENDANCE:THIS_MONTH ATTENDANCE:LAST_MONTH");
        assertThat(plan("그럼 화요일이랑 수요일은?", "AGENDA:NEXT_WEEK_TUE AGENDA:NEXT_WEEK_WED", "AGENDA", "NEXT_WEEK_MON", TUESDAY))
            .isEqualTo("AGENDA:NEXT_WEEK_TUE AGENDA:NEXT_WEEK_WED");
        // 다른 주로 바꾸거나, 이어 묻지 않은 주제를 더하지 않는다.
        assertThat(plan("그럼 화요일이랑 수요일은?", "AGENDA:THIS_WEEK_TUE AGENDA:THIS_WEEK_WED", "AGENDA", "NEXT_WEEK_MON", TUESDAY))
            .isEqualTo("PERIOD");
        assertThat(plan("그럼 이번 달이랑 지난달은?", "ATTENDANCE:THIS_MONTH BODY_TREND:LAST_MONTH", "ATTENDANCE", "TODAY", TUESDAY))
            .isEqualTo("SUBJECT");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        피티 잔여 횟수 그리고 이번 달 출석률  | PT_BALANCE   | true
        출석률이랑 단백질 알려줘           | ATTENDANCE   | true
        이번 주 수업 몇 시야?             | AGENDA       | false
        벤치 최고 기록 결과 알려줘          | BENCH_TREND  | false
        이번 달 피티 출석률              | ATTENDANCE   | false
        """)
    void aSingleToolCannotDropTheOtherRequest(String question, String topic, boolean omits) {
        assertThat(CoachToolPeriods.omits(question, Subject.of(topic), CoachIntent.read(question, true, null, null), true))
            .isEqualTo(omits);
    }
}
