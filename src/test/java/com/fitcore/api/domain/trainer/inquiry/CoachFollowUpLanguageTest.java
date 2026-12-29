package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Block;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Day;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Ranking;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;

/** 짧게 이어 묻는 말이 앞 답의 주제와 기간을 옳게 잇는지, 이어서는 안 될 때 그대로 두는지 확인한다. 이름은 모두 지어낸 것이다. */
class CoachFollowUpLanguageTest {

    // ---------------------------------------------------------------- 잇는 말

    /** 앞 답이 알려 준 값을 다시 묻거나 기간만 바꿔 보자는 말. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 주로 좁히면?                | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | THIS_WEEK
        지난달 기준으로 보면 어때?          | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_MONTH
        석 달로 넓혀서 보여줘              | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_3_MONTHS
        최근 2주 동안만 알려줘             | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_14_DAYS
        지난달로 바꾸면?                  | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_MONTH
        저번 달엔 어떻게 됐어?             | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_MONTH
        지난달은 몇 % 나왔어?              | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_MONTH
        그럼 비율은?                     | ATTENDANCE      | LAST_MONTH    | ATTENDANCE      | LAST_MONTH
        이번 주에 몇 번 왔어?              | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | THIS_WEEK
        지난달엔 몇 번이나 빠졌어?           | ATTENDANCE      | THIS_MONTH    | ATTENDANCE      | LAST_MONTH
        지난달엔 며칠이야?                 | WORKOUT_DATES   | THIS_MONTH    | WORKOUT_DATES   | LAST_MONTH
        최근 3개월은 며칠이나 했어?          | WORKOUT_DATES   | THIS_MONTH    | WORKOUT_DATES   | LAST_3_MONTHS
        지난달 최고는 몇 kg이야?            | BENCH_TREND     | LAST_3_MONTHS | BENCH_TREND     | LAST_MONTH
        그럼 정체기인 거야?                | BENCH_TREND     | LAST_MONTH    | PLATEAU         | LAST_MONTH
        제자리걸음이야?                   | BENCH_TREND     | LAST_3_MONTHS | PLATEAU         | LAST_3_MONTHS
        이번 달은 안 늘었어?               | BENCH_TREND     | LAST_3_MONTHS | PLATEAU         | THIS_MONTH
        그래도 늘고 있는 거 맞지?            | PLATEAU         | LAST_3_MONTHS | -               | -
        늘고 있는 거 맞지?                 | PLATEAU         | LAST_3_MONTHS | BENCH_TREND     | LAST_3_MONTHS
        이번 달은 얼마나 올랐어?             | PLATEAU         | LAST_3_MONTHS | BENCH_TREND     | THIS_MONTH
        이번 달은 얼마나 줄었어?             | BODY_TREND      | LAST_3_MONTHS | BODY_TREND      | THIS_MONTH
        정체는 아닌가?                    | BODY_TREND      | LAST_3_MONTHS | BODY_TREND      | LAST_3_MONTHS
        이번 주는 목표 채웠어?              | PROTEIN_GOAL    | TODAY         | PROTEIN_GOAL    | THIS_WEEK
        오늘은 몇 그램 먹었어?              | PROTEIN_GOAL    | THIS_WEEK     | PROTEIN_GOAL    | TODAY
        오늘은 얼마나 돼?                  | CALORIE_DEFICIT | THIS_WEEK     | CALORIE_DEFICIT | TODAY
        이 회원은 얼마나 남았어?             | PT_BALANCE      | TODAY         | PT_BALANCE      | TODAY
        다음 주는 누구야?                  | PT_UNSCHEDULED  | THIS_WEEK     | PT_UNSCHEDULED  | NEXT_WEEK
        이번 달로 넓히면 몇 명이야?           | INACTIVE        | LAST_14_DAYS  | INACTIVE        | THIS_MONTH
        """)
    void aShortFollowUpKeepsTheSubjectAndTakesTheSaidPeriod(String question, Topic last, Period lastPeriod, String topic,
                                                            String period) {
        CoachIntent intent = follow(question, last, lastPeriod);
        if (topic.equals("-")) {
            assertThat(intent.topics()).isEmpty();
            return;
        }
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(Topic.of(topic));
        assertThat(intent.periodFor(intent.topics().getFirst())).isEqualTo(Period.of(period));
    }

    /** 요일은 앞 일정의 주에서 찾는다. 누구나 빈 시간을 물으면 고른 회원이 아니라 전체 일정이다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        화요일만 볼까?              | NEXT_WEEK     | NEXT_WEEK_TUE | UNSAID
        목요일로 좁혀서 보여줘        | THIS_WEEK     | THIS_WEEK_THU | UNSAID
        이번 주 토요일만 따로 보면?    | NEXT_WEEK_MON | THIS_WEEK_SAT | UNSAID
        화요일은 몇 시야?            | NEXT_WEEK_MON | NEXT_WEEK_TUE | UNSAID
        목요일에도 있나요?           | NEXT_WEEK     | NEXT_WEEK_THU | UNSAID
        이번 주는 총 몇 건이야?       | NEXT_WEEK     | THIS_WEEK     | UNSAID
        몇 시에 있어?               | NEXT_WEEK_WED | NEXT_WEEK_WED | UNSAID
        화요일엔 누가 와?            | NEXT_WEEK     | NEXT_WEEK_TUE | TRAINER
        오늘은 누구누구야?            | THIS_WEEK     | TODAY         | TRAINER
        토요일은 아무도 없어?         | THIS_WEEK     | THIS_WEEK_SAT | TRAINER
        목욜은 비어 있나?            | NEXT_WEEK     | NEXT_WEEK_THU | TRAINER
        이 회원은 화요일 몇 시에 와?    | NEXT_WEEK     | NEXT_WEEK_TUE | ONE
        지금 고른 회원은 이번 주에 언제 와? | NEXT_WEEK   | THIS_WEEK     | ONE
        이 회원 이번 주만 보면?       | NEXT_WEEK     | THIS_WEEK     | ONE
        이 회원은 언제 와?           | NEXT_WEEK     | NEXT_WEEK     | ONE
        이 회원은 언제 와?           | NEXT_WEEK_MON | NEXT_WEEK     | ONE
        이 회원은 언제 와?           | TODAY         | THIS_WEEK     | ONE
        """)
    void anAgendaFollowUpKeepsWhoseAgendaItIs(String question, String lastPeriod, String period, Who who) {
        CoachIntent intent = follow(question, Topic.AGENDA, When.of(lastPeriod));
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(Topic.AGENDA);
        assertThat(intent.periodFor(Topic.AGENDA)).isEqualTo(When.of(period));
        assertThat(intent.who()).isEqualTo(who);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 주 기준으로는 어때?           | LOW_ATTENDANCE | THIS_WEEK
        최근 3개월로 넓히면?              | LOW_ATTENDANCE | LAST_3_MONTHS
        지난달은 누구야?                 | LOW_ATTENDANCE | LAST_MONTH
        지난달엔 누가 제일 낮았어?          | LOW_ATTENDANCE | LAST_MONTH
        지난달만 보면?                   | ROSTER_PLATEAU | LAST_MONTH
        이번 달은 누가 정체야?             | ROSTER_PLATEAU | THIS_MONTH
        누구야?                       | ROSTER_PLATEAU | LAST_3_MONTHS
        """)
    void aComparisonStaysAComparisonOfTheWholeRoster(String question, Ranking last, Period period) {
        CoachIntent intent = follow(question, last, Period.LAST_3_MONTHS);
        assertThat(intent.block()).isNull();
        assertThat(intent.ranking()).isEqualTo(last);
        assertThat(intent.periodFor(last)).isEqualTo(period);
        assertThat(intent.who()).isEqualTo(Who.EVERYONE);
        assertThat(intent.topics()).isEmpty();
    }

    /** 회원을 바꾼 뒤의 말은 지금 고른 회원의 이야기다. 앞 답의 기간만 이어받는다. */
    @Test
    void theNewlySelectedMemberKeepsOnlyTheSubjectAndPeriod() {
        for (String question : List.of("이 회원은 몇 퍼센트야?", "이분은 몇 번 왔어?", "그럼 지금 고른 회원은 비율이 얼마나 돼?")) {
            CoachIntent intent = follow(question, Topic.ATTENDANCE, Period.LAST_MONTH);
            assertThat(intent.topics()).as(question).containsExactly(Topic.ATTENDANCE);
            assertThat(intent.period()).as(question).isEqualTo(Period.LAST_MONTH);
            assertThat(intent.who()).as(question).isEqualTo(Who.ONE);
        }
        CoachIntent both = follow("이 회원 이번 달은 몇 퍼센트야?", Topic.ATTENDANCE, Period.LAST_MONTH);
        assertThat(both.period()).isEqualTo(Period.THIS_MONTH);
        assertThat(both.who()).isEqualTo(Who.ONE);
        assertThat(follow("이 회원은 정체야?", Topic.BENCH_TREND, Period.LAST_3_MONTHS).who()).isEqualTo(Who.ONE);
    }

    // ---------------------------------------------------------------- 트레이너의 전체 일정

    /** 회원을 골라 두었어도 그 회원 말고 내 일정이라고 했으면 전체 일정이다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이 회원 말고 내 이번 주 일정 알려줘        | THIS_WEEK
        선택한 회원 말고 전체 일정 이번 주로 보여줘    | THIS_WEEK
        이분 말고 다음 주 내 수업은?              | NEXT_WEEK
        내 다음 주 전체 수업 보여줘               | NEXT_WEEK
        제 이번 주 PT 일정은 몇 시예요?            | THIS_WEEK
        내 다음 주 화요일 수업 있어?              | NEXT_WEEK_TUE
        이 회원 말고 내 일정은?                  | TODAY
        """)
    void theTrainersOwnAgendaIsNotTheSelectedMembers(String question, String period) {
        CoachIntent intent = CoachIntent.read(question, true, null, null);
        assertThat(intent.block()).isNull();
        assertThat(intent.topics()).containsExactly(Topic.AGENDA);
        assertThat(intent.who()).isEqualTo(Who.TRAINER);
        assertThat(intent.periodFor(Topic.AGENDA)).isEqualTo(When.of(period));
    }

    @Test
    void theOwnAgendaTakesAPeriodOnlyFromAnAgenda() {
        assertThat(follow("이 회원 말고 내 일정은?", Topic.AGENDA, Period.NEXT_WEEK).period()).isEqualTo(Period.NEXT_WEEK);
        assertThat(follow("이 회원 말고 내 화요일 일정은?", Topic.AGENDA, Period.NEXT_WEEK).period()).isEqualTo(Day.NEXT_WEEK_TUE);
        assertThat(follow("이 회원 말고 내 일정은?", Topic.ATTENDANCE, Period.LAST_MONTH).periodFor(Topic.AGENDA))
            .isEqualTo(Period.TODAY);
        // 이어 묻는 말이 아니면 앞 일정의 주로 날짜를 만들지 않는다.
        assertThat(follow("내 전체 화요일 일정 알려줘", Topic.AGENDA, Period.NEXT_WEEK).block()).isEqualTo(Block.PERIOD);
    }

    // ---------------------------------------------------------------- 잇지 않는 말

    /** 앞 답에 없던 값이나 다른 뜻일 수 있는 말에는 앞 주제를 붙이지 않는다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        오늘은 몇 시에 있어?          | ATTENDANCE
        이번 달은 몇 퍼센트야?         | AGENDA
        이번 달은 몇 퍼센트야?         | WORKOUT_DATES
        지난달엔 얼마나 먹었어?        | BENCH_TREND
        이번 주는 몇 키로야?          | PROTEIN_GOAL
        정체는 아니지?              | ATTENDANCE
        얼마나 늘었어?              | ATTENDANCE
        얼마나 늘었어?              | CALORIE_DEFICIT
        늘었어 정체야?              | BENCH_TREND
        지난달은 언제 왔어?           | ATTENDANCE
        월요일은 누가 왔어?           | AGENDA
        다음 주 월요일로 바꾸면?       | AGENDA
        이 회원은 화요일 비어 있어?     | AGENDA
        화요일에 누가 없어?           | AGENDA
        3개월로 늘리면?             | PT_BALANCE
        이번 달은 몇 번이야?          | PT_BALANCE
        얼마야?                   | PT_BALANCE
        이번 주는 누구 있어?          | PT_UNSCHEDULED
        이 회원은 누구야?            | INACTIVE
        """)
    void aValueTheLastAnswerDidNotHaveIsNotAFollowUp(String question, Topic last) {
        assertThat(CoachFollowUpLanguage.normalize(question, last, Period.THIS_WEEK)).isSameAs(question);
        assertThat(follow(question, last, Period.THIS_WEEK).topics()).isEmpty();
    }

    /** 이름, 다른 주제, 비교, 앞 답과 다른 때를 말했으면 받은 그대로 둔다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "김하나는 몇 퍼센트야?", "이도은은 몇 퍼센트야?", "이도은은 지난달 몇 번 왔어?", "김하나 회원은 몇 퍼센트야?", "우리 회원은 몇 번 왔어?",
        "다른 회원은 몇 퍼센트야?", "그 사람은 몇 퍼센트야?", "이 회원들은 몇 번 왔어?", "지난달 매출만 보면?", "지난달 매출은 몇 퍼센트야?",
        "지난달보다 몇 퍼센트 늘었어?", "지난달이랑 이번 달만 보면?", "지난달 대비 몇 퍼센트야?", "지금은 몇 퍼센트야?", "요즘은 몇 번 왔어?",
        "최근에는 몇 번 왔어?", "지난 월요일만 보면?", "한 달로 넓히면?", "두 달만 보면?", "이번 분기만 보면?", "이번 달까지 보면?", "지난달부터 보면?",
        "따로 보면?", "어떻게 돼?", "맞아?", "그럼 지난달은?", "지난달은 맞아?", "지난달로 바꿔줘", "어디서 보면 돼?", "체중만 보면?",
        "전체로 넓히면?", "이 회원 말고 지난달만 보면?", "?", ""})
    void anythingUnknownLeavesTheQuestionAsItWas(String question) {
        for (Subject last : List.of(Topic.ATTENDANCE, Topic.AGENDA, Topic.BENCH_TREND, Ranking.LOW_ATTENDANCE)) {
            assertThat(CoachFollowUpLanguage.normalize(question, last, Period.THIS_MONTH)).isSameAs(question);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"다음 주 일정 보여줘", "다음 주 내 일정은?", "이 회원 다음 주 일정은?", "내일 일정 알려줘", "수요일 수업은 누구야?",
        "전체 일정 보여줘", "이 회원 말고 다른 회원 일정", "이 회원 빼고 전체 일정 보여줘", "이 회원 말고 출석률은?", "내 다음 주 수업 잡아줘",
        "이 회원 말고 이번 주 수업", "내 수업 몇 번 남았어?", "내 다음 주 수업 누가 없어?"})
    void aLessonQuestionThatDoesNotSayItIsTheTrainersOwnIsLeftAlone(String question) {
        for (Topic last : new Topic[] {null, Topic.AGENDA, Topic.ATTENDANCE}) {
            assertThat(CoachFollowUpLanguage.normalize(question, last, Period.NEXT_WEEK)).isSameAs(question);
        }
    }

    /** 되물은 뒤나 사용법 안내 뒤, 처음 묻는 말에는 이을 것이 없다. */
    @Test
    void thereIsNothingToContinueWithoutAnAnswer() {
        for (String question : List.of("지난달만 보면?", "이번 달은 몇 퍼센트야?", "수요일은 누구야?", "정체는 아니야?", "얼마나 늘었어?")) {
            assertThat(CoachFollowUpLanguage.normalize(question, null, null)).isSameAs(question);
            for (Topic last : List.of(Topic.GUIDE, Topic.UNKNOWN)) {
                assertThat(CoachFollowUpLanguage.normalize(question, last, Period.TODAY)).isSameAs(question);
                assertThat(follow(question, last, Period.TODAY).topics()).as(question).isEmpty();
            }
        }
    }

    // ---------------------------------------------------------------- 기간

    /** 말한 기간은 그 기간으로 답하거나 되묻는다. 앞 답의 기간이나 기본값으로 조용히 바꾸지 않는다. */
    @ParameterizedTest
    @EnumSource(value = Topic.class, mode = EnumSource.Mode.EXCLUDE, names = {"GUIDE", "UNKNOWN", "PT_BALANCE"})
    void aSaidPeriodIsNeverReplaced(Topic last) {
        Map<String, Period> known = Map.ofEntries(Map.entry("오늘", Period.TODAY), Map.entry("금일", Period.TODAY),
            Map.entry("이번 주", Period.THIS_WEEK), Map.entry("금주", Period.THIS_WEEK), Map.entry("다음 주", Period.NEXT_WEEK),
            Map.entry("담주", Period.NEXT_WEEK), Map.entry("이번 달", Period.THIS_MONTH), Map.entry("이달", Period.THIS_MONTH),
            Map.entry("지난달", Period.LAST_MONTH), Map.entry("저번 달", Period.LAST_MONTH), Map.entry("전월", Period.LAST_MONTH),
            Map.entry("최근 2주", Period.LAST_14_DAYS), Map.entry("지난 두 주", Period.LAST_14_DAYS),
            Map.entry("두 주 동안", Period.LAST_14_DAYS), Map.entry("이 주일", Period.LAST_14_DAYS),
            Map.entry("보름", Period.LAST_14_DAYS), Map.entry("최근 14일", Period.LAST_14_DAYS),
            Map.entry("3개월", Period.LAST_3_MONTHS), Map.entry("지난 세 달", Period.LAST_3_MONTHS),
            Map.entry("석 달", Period.LAST_3_MONTHS), Map.entry("삼 개월 동안", Period.LAST_3_MONTHS));
        List<String> unknown = List.of("어제", "그제", "내일", "모레", "지난주", "저번 주", "다다음 주", "다음 달", "지지난달", "저저번 주",
            "작년", "올해", "내년", "지난해", "상반기", "하반기", "지난 분기","최근 한 달", "한 달 동안", "일주일", "5월", "3일", "4주", "6개월",
            "12주", "13개월", "2달", "2년");
        String asked = last == Topic.AGENDA ? "은 몇 시야?" : last.scope == CoachIntent.Scope.ROSTER ? "은 누구야?" : "은 얼마나 돼?";
        for (When lastPeriod : List.of(Period.NEXT_WEEK, Period.THIS_WEEK, Period.LAST_MONTH)) {
            for (String tail : List.of("만 보면?", asked)) {
                known.forEach((said, period) -> {
                    CoachIntent intent = follow(said + tail, last, lastPeriod);
                    assertThat(intent.topics()).as(said + tail).containsExactly(last);
                    assertThat(intent.block()).as(said + tail).isNull();
                    assertThat(intent.period()).as(said + tail).isEqualTo(period);
                });
                for (String said : unknown) {
                    CoachIntent intent = follow(said + tail, last, lastPeriod);
                    assertThat(intent.topics()).as(said + tail).containsExactly(last);
                    assertThat(intent.block()).as(said + tail).isEqualTo(Block.PERIOD);
                }
                // 주말은 CoachIntent 가 일정에서만 기간으로 알아본다. 다른 주제에서는 무엇을 묻는지부터 되묻는다.
                for (String said : List.of("주말", "이번 주말", "지난 주말")) {
                    CoachIntent intent = follow(said + tail, last, lastPeriod);
                    if (last == Topic.AGENDA) assertThat(intent.block()).as(said + tail).isEqualTo(Block.PERIOD);
                    assertThat(intent.topics().isEmpty() || intent.block() == Block.PERIOD).as(said + tail).isTrue();
                }
            }
        }
    }

    /** 하루는 일정에만 있고, 어느 주인지 모르는 요일은 되묻는다. */
    @Test
    void aWeekdayNeedsAnAgendaAndItsWeek() {
        assertThat(follow("월요일만 볼까요?", Topic.AGENDA, Period.TODAY).block()).isEqualTo(Block.PERIOD);
        assertThat(follow("월요일은 몇 시야?", Topic.AGENDA, Period.THIS_MONTH).block()).isEqualTo(Block.PERIOD);
        assertThat(follow("월요일만 볼까요?", Topic.ATTENDANCE, Period.THIS_WEEK).block()).isEqualTo(Block.PERIOD);
        assertThat(follow("월요일은 늘었어?", Topic.BENCH_TREND, Period.LAST_3_MONTHS).block()).isEqualTo(Block.PERIOD);
        assertThat(follow("이번 주 다음 주만 보면?", Topic.AGENDA, Period.TODAY).block()).isEqualTo(Block.PERIOD);
    }

    /** 바꾼 말을 다시 읽어도 더 바뀌지 않고, 질문의 다른 글자가 따라오지 않는다. */
    @Test
    void theRewrittenQuestionIsStable() {
        for (String question : List.of("지난달만 따로 보면?", "이 회원은 몇 퍼센트야?", "그럼 몇 번이야?")) {
            String once = CoachFollowUpLanguage.normalize(question, Topic.ATTENDANCE, Period.THIS_MONTH);
            assertThat(once).isNotEqualTo(question).startsWith("그럼");
            assertThat(CoachFollowUpLanguage.normalize(once, Topic.ATTENDANCE, Period.THIS_MONTH)).isSameAs(once);
        }
    }

    private static CoachIntent follow(String question, Subject last, When lastPeriod) {
        return CoachIntent.read(question, true, last, lastPeriod);
    }
}
