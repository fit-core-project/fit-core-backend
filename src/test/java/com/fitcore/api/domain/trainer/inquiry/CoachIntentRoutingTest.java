package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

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
import com.fitcore.api.global.error.exception.BusinessException;

/** 회원 전체를 비교하는 질문과 하루 일정의 뜻만 확인한다. 이름은 모두 지어낸 것이다. */
class CoachIntentRoutingTest {

    // ---------------------------------------------------------------- 회원 비교

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번달 출석률 가장 낮은 회원                       | LOW_ATTENDANCE | THIS_MONTH
        출석률 가장 낮은 회원                             | LOW_ATTENDANCE | THIS_MONTH
        이번 달 PT 출석률이 제일 낮은 회원은 누구인가요?       | LOW_ATTENDANCE | THIS_MONTH
        지난달에 출석률이 제일 저조한 회원이 누군지 알려줘      | LOW_ATTENDANCE | LAST_MONTH
        누가 이번 주 출석률 제일 낮아?                      | LOW_ATTENDANCE | THIS_WEEK
        최근 3개월 동안 출석률이 가장 안 좋은 사람 찾아줘       | LOW_ATTENDANCE | LAST_3_MONTHS
        지난 2주간 우리 회원 중 출석률 꼴찌 누구야            | LOW_ATTENDANCE | LAST_14_DAYS
        출석률이 회원 중 제일 낮은 분 알려주세요              | LOW_ATTENDANCE | THIS_MONTH
        가장 출석률이 낮은 회원 이름 좀 알려줄래?             | LOW_ATTENDANCE | THIS_MONTH
        어떤 회원이 지금 출석률 가장 낮아?                   | LOW_ATTENDANCE | THIS_MONTH
        오늘까지 이번 달 출석률 최저 회원                    | LOW_ATTENDANCE | THIS_MONTH
        지난달 담당 회원 중 출석률이 가장 낮은 회원은 누구였어?   | LOW_ATTENDANCE | LAST_MONTH
        최근 중량이 정체된 회원 찾아줘                       | ROSTER_PLATEAU | LAST_3_MONTHS
        중량 정체된 회원 있어?                             | ROSTER_PLATEAU | LAST_3_MONTHS
        이번 달 운동 중량이 안 늘고 있는 회원 보여줘           | ROSTER_PLATEAU | THIS_MONTH
        지난달 근력이 정체기인 사람 몇 명이야?                | ROSTER_PLATEAU | LAST_MONTH
        우리 회원 중량 정체된 사람 알려줘                    | ROSTER_PLATEAU | LAST_3_MONTHS
        중량이 요즘 늘지 않는 회원 누구야                    | ROSTER_PLATEAU | LAST_3_MONTHS
        누가 중량 정체됐어?                               | ROSTER_PLATEAU | LAST_3_MONTHS
        """)
    void aRosterComparisonIsReadLocallyWithOrWithoutASelection(String question, Ranking ranking, Period period) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.block()).isNull();
            assertThat(intent.ranking()).isEqualTo(ranking);
            assertThat(intent.certain()).isTrue();
            assertThat(intent.periodFor(ranking)).isEqualTo(period);
            assertThat(intent.who()).isEqualTo(Who.EVERYONE);
            assertThat(intent.named()).isFalse();
            // 모델의 후보는 topics 뿐이다.
            assertThat(intent.topics()).isEmpty();
        }
    }

    /** 이름, 고른 회원, 다른 조건, 반대말, 겹친 질문은 전체의 답으로도 고른 회원의 답으로도 바꾸지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "김하나 회원이 이번 달 출석률 가장 낮은 회원이야?", "김하나 출석률 가장 낮은 회원이야?", "출석률 가장 낮은 회원 김하나 맞아?",
        "이 회원이 출석률 가장 낮은 회원이야?", "출석률 이 회원이 가장 낮은 회원이야?", "선택한 회원이 출석률 제일 낮은 사람이야?",
        "이번 달 이 회원 출석률 가장 낮은 사람이야?", "김하나 회원이랑 박두리 회원 중 출석률 가장 낮은 회원",
        "출석률 가장 높은 회원", "가장 많이 출석한 회원 알려줘", "출석률 낮은 회원 알려줘", "출석률 가장 안 낮은 회원",
        "결석률 가장 낮은 회원", "노쇼 가장 많은 회원", "신규 회원 중 출석률 가장 낮은 회원", "출석률 가장 낮은 회원 3명",
        "출석률 가장 낮은 회원 말고 알려줘", "출석률 가장 낮은 회원 PT 일정 알려줘", "운동 출석률 가장 낮은 회원",
        "출석률 가장 낮고 중량 정체된 회원", "체중이 가장 낮고 출석률 가장 낮은 회원",
        "김하나 중량이 정체된 회원이야?", "이 회원 중량이 정체된 회원이야?", "체중이 정체된 회원 찾아줘", "몸무게가 정체된 회원 찾아줘",
        "벤치 정체된 회원 찾아줘", "스쿼트 중량이 정체된 회원", "정체된 회원 찾아줘", "볼륨이 정체된 회원", "중량이 정체되지 않은 회원 찾아줘",
        "중량 정체 없는 회원", "중량이 가장 정체된 회원", "중량 정체된 회원이랑 운동 안 한 회원", "중량이 정체된 회원 체중 알려줘"})
    void aComparisonWithAnythingElseInItIsRefused(String question) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.ranking()).isNull();
            assertThat(intent.topics()).isEmpty();
            assertThat(intent.block()).isEqualTo(Block.COMPARE);
        }
    }

    /** 회원 전체라고 말하지 않은 질문은 전부터 하던 대로 고른 회원 한 명의 이야기다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 달 출석률 알려줘           | ATTENDANCE
        이번 달 출석률 가장 낮아?        | ATTENDANCE
        김가은 회원 출석률 제일 낮아?     | ATTENDANCE
        벤치 정체야? 김하나 회원         | PLATEAU
        체중 정체기야?                 | BODY_TREND
        """)
    void aQuestionAboutOneMemberIsNotTurnedIntoAComparison(String question, Topic topic) {
        CoachIntent intent = read(question, true);
        assertThat(intent.ranking()).isNull();
        assertThat(intent.topics()).containsExactly(topic);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        지난주 출석률 가장 낮은 회원                 | PERIOD
        5월 출석률 가장 낮은 회원                   | PERIOD
        이번 달이랑 지난달 출석률 가장 낮은 회원        | COMPARE
        이번 주 월요일 출석률 가장 낮은 회원           | PERIOD
        다음 주 월요일 중량 정체된 회원               | PERIOD
        최근 한 달 중량 정체된 회원                  | PERIOD
        출석률 가장 낮은 회원에게 메시지 보내줘         | CHANGE
        """)
    void aComparisonNeverAnswersAnotherPeriodOrAction(String question, Block block) {
        assertThat(read(question, true).block()).isEqualTo(block);
    }

    @Test
    void askingHowToFindThemIsStillAGuideQuestion() {
        assertThat(read("출석률 가장 낮은 회원 찾는 방법 알려줘", true).topics()).containsExactly(Topic.GUIDE);
    }

    // ---------------------------------------------------------------- 하루 일정

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        다음주 월요일 PT 일정 알려줘            | NEXT_WEEK_MON
        다음 주 화요일 수업 몇 개야             | NEXT_WEEK_TUE
        담주 수욜 PT 있어?                   | NEXT_WEEK_WED
        다음 주 목요일에 PT 몇 시야?           | NEXT_WEEK_THU
        다음 주의 금요일 예약 보여줘            | NEXT_WEEK_FRI
        다음 주 토요일 PT 스케줄 어떻게 돼?      | NEXT_WEEK_SAT
        다음 주 일요일 일정                   | NEXT_WEEK_SUN
        이번 주 월요일 일정 알려줘              | THIS_WEEK_MON
        이번 주 월요일 PT 있었어?              | THIS_WEEK_MON
        이번주 화요일날 수업 있나요?            | THIS_WEEK_TUE
        금주 수요일 PT 일정                   | THIS_WEEK_WED
        이번 주 목요일 PT 알려줘               | THIS_WEEK_THU
        이번 주 금요일은 PT 언제야?             | THIS_WEEK_FRI
        이번 주 토요일 총 몇 건 예약이야?        | THIS_WEEK_SAT
        이번 주 일요일 PT 안 잡혔어?            | THIS_WEEK_SUN
        """)
    void oneDayOfThisOrNextWeekIsOneDayOfTheAgenda(String question, Day day) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(Topic.AGENDA);
        assertThat(intent.periodFor(Topic.AGENDA)).isEqualTo(day);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        다음 주 월요일 PT 일정                 | UNSAID   | false
        다음 주 월요일 회원 PT 일정             | UNSAID   | false
        다음 주 월요일 내 수업                  | TRAINER  | false
        나의 다음 주 월요일 일정                | TRAINER  | false
        다음 주 월요일에 누구 수업 있어?          | EVERYONE | false
        다음 주 월요일 수업 있는 회원 알려줘       | EVERYONE | false
        이 회원이 다음 주 월요일 PT 있어?         | ONE      | false
        김하나 회원 다음 주 월요일 PT 일정        | ONE      | true
        """)
    void theDayKeepsWhoseAgendaItIs(String question, Who who, boolean named) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.periodFor(Topic.AGENDA)).isEqualTo(Day.NEXT_WEEK_MON);
        assertThat(intent.who()).isEqualTo(who);
        assertThat(intent.named()).isEqualTo(named);
    }

    /** 하루로 정하지 못하면 한 주 전체로 넓히지 않고 되묻는다. 요일만 말한 질문은 전부터 되물었다. */
    @ParameterizedTest
    @ValueSource(strings = {
        "금요일 일정", "월욜 일정 알려줘", "이번 월요일 일정", "다음 월요일 일정", "지난주 월요일 일정", "다다음 주 월요일 PT 일정",
        "다음 달 월요일 일정", "이번 달 월요일 일정", "오늘 월요일 일정", "매주 월요일 일정", "내일이나 다음 주 월요일 일정",
        "다음 주 월요일이랑 화요일 일정", "다음 주 월, 수요일 일정", "다음 주 월수금 PT 일정", "다음 주 월 PT 일정", "다음 주 월~금 일정",
        "다음 주 월요일부터 일정", "다음 주 월요일까지 PT 일정", "다음 주 월요일 빼고 PT 일정", "다음 주 월요일 이후 일정",
        "이번 주나 다음 주 월요일 일정", "다음 주 일정이랑 월요일 일정", "이번 주말 PT 일정", "다음 주 평일 일정", "이번 주 초반 일정",
        "다음 주 첫날 PT 일정", "next week monday 일정", "다음 주 월요일 4일 일정", "다음 주 월요일 오전 PT 일정",
        "다음 주 월요일 김하나 PT 일정", "다음 주 월요일 PT 일정이랑 날씨 알려줘", "다음 주 월요일 PT 일정 엑셀로"})
    void anUnclearDayIsNeverWidenedToTheWeek(String question) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.topics()).contains(Topic.AGENDA);
            assertThat(intent.block()).isEqualTo(Block.PERIOD);
        }
    }

    /** 하루는 일정에만 있다. 겹친 질문은 모델에게 고르게 하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"이번 주 월요일 출석 알려줘", "이번 주 월요일 단백질 목표 달성", "이번 주 월요일 벤치 추이", "이번 주 월요일 운동 며칠 했어?",
        "다음 주 월요일 PT 안 잡힌 회원 알려줘", "다음 주 월요일 PT 일정이랑 출석 알려줘", "다음 주 월요일 PT 어때?", "다음 주 월요일 PT 회원 알려줘",
        "이번 주 월요일 PT 어땠어?", "이번 주말 체중 변화", "이번 주 월수금 출석"})
    void aDayOfAnythingElseIsRefusedWithoutThePlanner(String question) {
        CoachIntent intent = read(question, true);
        assertThat(intent.topics()).isNotEmpty();
        assertThat(intent.block()).isEqualTo(Block.PERIOD);
    }

    /** 요일처럼 보이는 글자가 있어도 한 주를 물었으면 한 주다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        다음 주 일정 알려줘              | AGENDA         | NEXT_WEEK
        다음 주 수업 몇 개야             | AGENDA         | NEXT_WEEK
        이번 주 중에 수업 있어?           | AGENDA         | THIS_WEEK
        이번 주 무슨 요일에 수업 있어?      | AGENDA         | THIS_WEEK
        이번 주 PT 안 잡힌 회원 알려줘     | PT_UNSCHEDULED | THIS_WEEK
        다음 주 토탈 PT 일정             | AGENDA         | NEXT_WEEK
        이번 주 초과 칼로리 알려줘         | CALORIE_DEFICIT | THIS_WEEK
        출석 이번 주 말해줘               | ATTENDANCE     | THIS_WEEK
        """)
    void aWholeWeekStaysAWholeWeek(String question, Topic topic, Period period) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.topics()).containsExactly(topic);
        assertThat(intent.periodFor(topic)).isEqualTo(period);
    }

    @Test
    void changingAnAppointmentOrAskingHowIsNotAnAgendaQuestion() {
        assertThat(read("다음 주 월요일 PT 예약해줘", true).block()).isEqualTo(Block.CHANGE);
        assertThat(follow("다음 주 월요일로 옮겨줘", Topic.AGENDA, Period.TODAY).block()).isEqualTo(Block.CHANGE);
        assertThat(read("다음 주 월요일 PT 예약하는 방법", true).topics()).containsExactly(Topic.GUIDE);
    }

    // ---------------------------------------------------------------- 이어 묻기

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        다음주 월요일              | TODAY         | NEXT_WEEK_MON
        다음 주 월요일은?          | THIS_WEEK_FRI | NEXT_WEEK_MON
        그럼 이번 주 금요일은 어때?  | NEXT_WEEK_MON | THIS_WEEK_FRI
        그럼 화요일은?             | NEXT_WEEK_MON | NEXT_WEEK_TUE
        화요일은?                 | NEXT_WEEK     | NEXT_WEEK_TUE
        그럼 수요일 일정은?         | THIS_WEEK_MON | THIS_WEEK_WED
        그럼 내 일정은?            | NEXT_WEEK_MON | NEXT_WEEK_MON
        그럼 이 회원은?            | NEXT_WEEK_MON | NEXT_WEEK_MON
        그럼 다음 주는?            | NEXT_WEEK_MON | NEXT_WEEK
        오늘은?                   | NEXT_WEEK_MON | TODAY
        오늘 일정 알려줘            | NEXT_WEEK_MON | TODAY
        일정 알려줘                | NEXT_WEEK_MON | TODAY
        그럼 다음 PT는 언제야?      | NEXT_WEEK_MON | THIS_WEEK
        """)
    void anAgendaFollowUpKeepsOrChangesTheDay(String question, String lastPeriod, String period) {
        CoachIntent intent = follow(question, Topic.AGENDA, When.of(lastPeriod));
        assertThat(intent.block()).isNull();
        assertThat(intent.topics()).containsExactly(Topic.AGENDA);
        assertThat(intent.periodFor(Topic.AGENDA)).isEqualTo(When.of(period));
    }

    /** 어느 주인지 앞 답에도 없거나, 이어 묻는 말이 아니거나, 다른 말이 섞였으면 앞 답의 날을 쓰지 않는다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        월요일은?                | TODAY
        월요일은?                | THIS_MONTH
        월요일 일정 알려줘         | NEXT_WEEK_MON
        지난 월요일은?            | THIS_WEEK
        지난주 월요일은?          | THIS_WEEK_FRI
        화요일이랑 수요일은?       | NEXT_WEEK_MON
        그럼 김하나 일정은?        | NEXT_WEEK_MON
        그럼 내일은?             | NEXT_WEEK_MON
        그럼 주말은?             | NEXT_WEEK_MON
        """)
    void anUnclearFollowUpIsRefused(String question, String lastPeriod) {
        CoachIntent intent = follow(question, Topic.AGENDA, When.of(lastPeriod));
        assertThat(intent.ranking()).isNull();
        assertThat(intent.topics().isEmpty() || intent.block() == Block.PERIOD).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        단백질은?               | PROTEIN_GOAL   | THIS_WEEK
        출석은?                 | ATTENDANCE     | THIS_MONTH
        그럼 체중 변화는?         | BODY_TREND     | LAST_3_MONTHS
        그럼 PT 안 잡힌 회원은?   | PT_UNSCHEDULED | THIS_WEEK
        PT 남은 횟수는?          | PT_BALANCE     | TODAY
        """)
    void theDayIsNeverReusedForAnotherSubject(String question, Topic topic, Period period) {
        for (Day last : List.of(Day.THIS_WEEK_MON, Day.NEXT_WEEK_MON)) {
            CoachIntent intent = follow(question, Topic.AGENDA, last);
            assertThat(intent.block()).isNull();
            assertThat(intent.topics()).containsExactly(topic);
            assertThat(intent.periodFor(topic)).isEqualTo(period);
        }
    }

    @Test
    void aBareDayContinuesOnlyAnAgenda() {
        assertThat(read("다음주 월요일", true).topics()).isEmpty();
        assertThat(follow("다음주 월요일", Topic.ATTENDANCE, Period.THIS_MONTH).block()).isEqualTo(Block.PERIOD);
        assertThat(follow("다음주 월요일", Ranking.LOW_ATTENDANCE, Period.THIS_MONTH).block()).isEqualTo(Block.PERIOD);
        assertThat(follow("다음주 월요일", Topic.UNKNOWN, Period.TODAY).topics()).isEmpty();
        assertThat(follow("다음주 월요일 매출은?", Topic.AGENDA, Period.TODAY).topics()).isEmpty();
    }

    /** 요일만 말한 일정에 다른 주제가 쓰던 주를 붙여 날짜를 만들지 않는다. */
    @Test
    void theWeekOfAnotherSubjectNeverBecomesADate() {
        for (Subject last : List.of(Topic.ATTENDANCE, Topic.PT_UNSCHEDULED, Ranking.LOW_ATTENDANCE)) {
            CoachIntent intent = follow("그럼 화요일 일정은?", last, Period.THIS_WEEK);
            assertThat(intent.topics()).containsExactly(Topic.AGENDA);
            assertThat(intent.block()).isEqualTo(Block.PERIOD);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        그럼 지난달은?            | LAST_MONTH
        이번 달은 어때?           | THIS_MONTH
        최근 3개월로 보여줘        | LAST_3_MONTHS
        지난 2주간은?             | LAST_14_DAYS
        다음 주는?               | NEXT_WEEK
        """)
    void aComparisonIsContinuedWithAnotherPeriod(String question, Period period) {
        for (Ranking last : Ranking.values()) {
            CoachIntent intent = follow(question, last, Period.THIS_WEEK);
            assertThat(intent.block()).isNull();
            assertThat(intent.ranking()).isEqualTo(last);
            assertThat(intent.topics()).isEmpty();
            assertThat(intent.periodFor(last)).isEqualTo(period);
        }
    }

    @Test
    void aComparisonIsNotContinuedForOneMemberOrANewSubject() {
        for (String question : List.of("그럼 이 회원은?", "이분은?", "그럼 이도은은?")) {
            CoachIntent intent = follow(question, Ranking.LOW_ATTENDANCE, Period.THIS_MONTH);
            assertThat(intent.ranking()).as(question).isNull();
            assertThat(intent.block()).as(question).isEqualTo(Block.COMPARE);
        }
        for (String question : List.of("그럼 김하나 회원은?", "지난달 매출은?", "그럼 날씨는?")) {
            CoachIntent intent = follow(question, Ranking.LOW_ATTENDANCE, Period.THIS_MONTH);
            assertThat(intent.ranking()).as(question).isNull();
            assertThat(intent.topics()).as(question).isEmpty();
        }
    }

    /** 비교의 기간은 비교에서만 이어받는다. 일정에서 말한 오늘이나 하루로 회원을 비교하지 않는다. */
    @Test
    void aComparisonTakesItsPeriodOnlyFromAComparison() {
        assertThat(follow("중량 정체된 회원은?", Ranking.LOW_ATTENDANCE, Period.LAST_MONTH).periodFor(Ranking.ROSTER_PLATEAU))
            .isEqualTo(Period.LAST_MONTH);
        for (When last : List.of(Period.TODAY, Period.NEXT_WEEK, Day.THIS_WEEK_MON, Day.NEXT_WEEK_MON)) {
            CoachIntent intent = follow("그럼 출석률 가장 낮은 회원은?", Topic.AGENDA, last);
            assertThat(intent.block()).isNull();
            assertThat(intent.periodFor(Ranking.LOW_ATTENDANCE)).isEqualTo(Period.THIS_MONTH);
        }
        assertThat(follow("벤치 추이는?", Ranking.LOW_ATTENDANCE, Period.THIS_MONTH).periodFor(Topic.BENCH_TREND))
            .isEqualTo(Period.LAST_3_MONTHS);
        assertThat(follow("그럼 누구 수업 있어?", Ranking.LOW_ATTENDANCE, Period.THIS_MONTH).periodFor(Topic.AGENDA))
            .isEqualTo(Period.TODAY);
    }

    // ---------------------------------------------------------------- 정해진 값

    @ParameterizedTest
    @EnumSource(Ranking.class)
    void everySuggestedComparisonIsUnderstood(Ranking ranking) {
        CoachIntent intent = read(ranking.sample(), true);
        assertThat(intent.ranking()).isEqualTo(ranking);
        assertThat(intent.block()).isNull();
        assertThat(intent.periodFor(ranking)).isEqualTo(ranking.usual());
    }

    @Test
    void theNewNamesAreTheContractAndStayOutOfThePlannerVocabulary() {
        assertThat(Ranking.values()).extracting(Enum::name).containsExactly("LOW_ATTENDANCE", "ROSTER_PLATEAU");
        assertThat(Day.values()).extracting(Enum::name).containsExactly(
            "THIS_WEEK_MON", "THIS_WEEK_TUE", "THIS_WEEK_WED", "THIS_WEEK_THU", "THIS_WEEK_FRI", "THIS_WEEK_SAT", "THIS_WEEK_SUN",
            "NEXT_WEEK_MON", "NEXT_WEEK_TUE", "NEXT_WEEK_WED", "NEXT_WEEK_THU", "NEXT_WEEK_FRI", "NEXT_WEEK_SAT", "NEXT_WEEK_SUN");
        assertThat(Topic.values()).extracting(Enum::name).doesNotContain("LOW_ATTENDANCE", "ROSTER_PLATEAU");
    }

    @Test
    void onlyPairsWeCanAnswerAreAllowed() {
        for (Day day : Day.values()) {
            for (Topic topic : Topic.values()) assertThat(topic.allows(day)).isEqualTo(topic == Topic.AGENDA);
            for (Ranking ranking : Ranking.values()) assertThat(ranking.allows(day)).isFalse();
        }
        for (Period period : Period.values()) {
            for (Topic topic : Topic.values()) assertThat(topic.allows(period)).isTrue();
            for (Ranking ranking : Ranking.values()) assertThat(ranking.allows(period)).isEqualTo(period != Period.NEXT_WEEK);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "low_attendance", "LOW_ATTENDANCE ", "NEXT_WEEK_MONDAY", "next_week_mon", "LAST_WEEK_MON", "SECRET"})
    void contextNamesMustMatchExactlyAndAreNotEchoed(String value) {
        assertThatThrownBy(() -> Subject.of(value)).isInstanceOf(BusinessException.class).hasMessageNotContaining("SECRET");
        assertThatThrownBy(() -> When.of(value)).isInstanceOf(BusinessException.class).hasMessageNotContaining("SECRET");
        assertThatThrownBy(() -> Subject.of(null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> When.of(null)).isInstanceOf(BusinessException.class);
    }

    /** 가장 긴 질문도 되돌아가며 찾느라 멈추지 않는다. */
    @Test
    void longRepeatedInputIsReadQuickly() {
        long started = System.nanoTime();
        for (String piece : List.of("가장", "가장낮", "정체", "정체된", "안늘", "회원", "회원중에", "월", "다음 주 월 ", "월요일", "다음주월요일",
            "출석률이", "중량이", "늘지", "누구", "간동안기준")) {
            for (String tail : List.of("", "출석률 가장 낮은 회원", "중량 정체된 회원", "다음 주 월요일 PT 일정")) {
                String question = piece.repeat((300 - tail.length()) / piece.length()) + tail;
                follow(question, Topic.AGENDA, Day.NEXT_WEEK_MON);
                follow(question, Ranking.LOW_ATTENDANCE, Period.THIS_MONTH);
            }
        }
        assertThat(System.nanoTime() - started).isLessThan(3_000_000_000L);
    }

    private static CoachIntent read(String question, boolean selected) {
        return CoachIntent.read(question, selected, null, null);
    }

    private static CoachIntent follow(String question, Subject last, When lastPeriod) {
        return CoachIntent.read(question, true, last, lastPeriod);
    }
}
