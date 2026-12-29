package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Block;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Ranking;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;

/**
 * 입말이 CoachIntent 의 어떤 뜻이 되는지, 그리고 뜻을 정할 수 없는 말이 여전히 되묻는지 본다. 이름은 모두 지어낸 것이다.
 */
class CoachLessonLanguageTest {

    // ---------------------------------------------------------------- 답하는 말

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        다음 주 화요일에 누가 와?                    | NEXT_WEEK_TUE | EVERYONE
        담주 목욜에 누구누구 오나요?                  | NEXT_WEEK_THU | EVERYONE
        이번 주 토요일에 오는 회원 몇 명이야?           | THIS_WEEK_SAT | EVERYONE
        이번 주 목요일에 누가 오는지 알려줘             | THIS_WEEK_THU | EVERYONE
        이 회원 다음 주 금요일에 몇 시에 와?            | NEXT_WEEK_FRI | ONE
        이 친구 다음 주 화요일에 몇 시쯤 와?            | NEXT_WEEK_TUE | ONE
        다음 주 토요일엔 몇 시에 오셔?                 | NEXT_WEEK_SAT | ONE
        이번 주 화요일 PT 몇 시에 끝나?                | THIS_WEEK_TUE | UNSAID
        다음 주 월요일 레슨 몇 시부터 시작해요?          | NEXT_WEEK_MON | UNSAID
        이번 주 목요일 수업 몇 시더라                  | THIS_WEEK_THU | UNSAID
        다음 주 화요일 수업 누구더라?                  | NEXT_WEEK_TUE | EVERYONE
        이번 주 금요일 예약 있었던가?                  | THIS_WEEK_FRI | UNSAID
        이번 주 월요일 수업 있었지?                    | THIS_WEEK_MON | UNSAID
        다음 주 일요일 예약 비었어?                    | NEXT_WEEK_SUN | UNSAID
        다음 주 수요일 일정 뭐야?                     | NEXT_WEEK_WED | UNSAID
        이번 주 토요일 예약 뭐뭐 있지?                 | THIS_WEEK_SAT | UNSAID
        다음 주 수요일 일정 쭉 보여줘                  | NEXT_WEEK_WED | UNSAID
        다음 주 화요일 수업 취소된 건 빼고 알려줘        | NEXT_WEEK_TUE | UNSAID
        이번 주 토요일 마지막 타임 누구야?              | THIS_WEEK_SAT | EVERYONE
        다음 주 월요일 첫 수업 몇 시야?                | NEXT_WEEK_MON | UNSAID
        다음 주 목요일 몇 타임이야?                    | NEXT_WEEK_THU | UNSAID
        요번 주 금욜 PT 있어?                       | THIS_WEEK_FRI | UNSAID
        차주 월요일 수업 알려줘                       | NEXT_WEEK_MON | UNSAID
        다음 주에 언제 와?                          | NEXT_WEEK     | ONE
        이분 이번 주에 언제언제 오세요?                | THIS_WEEK     | ONE
        오늘 누가 오지?                            | TODAY         | EVERYONE
        다음 주 레슨 잡혔어?                         | NEXT_WEEK     | UNSAID
        이번 주에 PT 잡아 놨나?                      | THIS_WEEK     | UNSAID
        이번 주에 세션 잡힌 거 있어?                   | THIS_WEEK     | UNSAID
        이번 한 주 수업 일정 알려줘                    | THIS_WEEK     | UNSAID
        차주 스케줄 알려줘                           | NEXT_WEEK     | UNSAID
        """)
    void aLessonOrAVisitIsTheAgenda(String question, String period, Who who) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(Topic.AGENDA);
        assertThat(intent.periodFor(Topic.AGENDA)).isEqualTo(When.of(period));
        assertThat(intent.who()).isEqualTo(who);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        지난달 PT 빠진 날 있었나?                  | LAST_MONTH
        이번 달 수업 또 빠졌어?                    | THIS_MONTH
        이번 달 레슨 한 번도 안 빠졌어?              | THIS_MONTH
        지난달에 몇 번 빠졌어?                     | LAST_MONTH
        지난달에 펑크 낸 적 있나?                   | LAST_MONTH
        최근 3개월 동안 수업 펑크 몇 번 냈어, 노쇼는?   | LAST_3_MONTHS
        이번 주 수업 빼먹었어?                     | THIS_WEEK
        지난달에 못 온 날 있어?                    | LAST_MONTH
        이번 주에 안 나왔어?                      | THIS_WEEK
        최근 2주 연락 없이 안 온 적 있어?            | LAST_14_DAYS
        이번 달에 몇 번 오셨어?                    | THIS_MONTH
        지난달에 몇 번 나왔어요?                    | LAST_MONTH
        요번 달 잘 나오고 있어?                    | THIS_MONTH
        이번 달 안 빠지고 잘 왔어?                  | THIS_MONTH
        금월 출석률 알려줘                        | THIS_MONTH
        """)
    void missingOrComingToLessonsIsAttendance(String question, String period) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(Topic.ATTENDANCE);
        assertThat(intent.periodFor(Topic.ATTENDANCE)).isEqualTo(When.of(period));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        지난달에 가장 안 나온 회원은 누구야?            | LAST_MONTH
        이번 주에 누가 제일 안 왔어?                  | THIS_WEEK
        지난달 출석 제일 안 한 회원 알려줘              | LAST_MONTH
        지난달 출석률 꼴찌인 회원 알려줘                | LAST_MONTH
        이번 달 출석률 최하위인 분이 누구세요?           | THIS_MONTH
        최근 2주 출석률 바닥이 누구야?                 | LAST_14_DAYS
        이번 달 참석률 가장 낮았던 사람 누구였지?         | THIS_MONTH
        지난달 출석률 제일 안 좋았던 회원 누구더라        | LAST_MONTH
        요번 달 출석률 제일 저조하신 분 누구신지 알려줘     | THIS_MONTH
        """)
    void theLowestAttendanceIsFoundInTheWholeRoster(String question, String period) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.block()).isNull();
            assertThat(intent.ranking()).isEqualTo(Ranking.LOW_ATTENDANCE);
            assertThat(intent.periodFor(Ranking.LOW_ATTENDANCE)).isEqualTo(When.of(period));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 주 예약 안 넣은 회원 알려줘               | THIS_WEEK
        다음 주 스케줄 아직 못 짠 사람 누구야?           | NEXT_WEEK
        이번 주 수업 일정을 정하지 않은 회원 누구야?       | THIS_WEEK
        차주 예약하지 않은 회원 알려줘                  | NEXT_WEEK
        다음 주 스케줄 빈 회원 알려줘                   | NEXT_WEEK
        이번 주 아직 예약 전인 회원 명단                | THIS_WEEK
        요번 주 수업 안 잡은 회원들 알려줘               | THIS_WEEK
        """)
    void aMemberWithoutABookingIsUnscheduled(String question, String period) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.block()).isNull();
            assertThat(intent.topics()).containsExactly(Topic.PT_UNSCHEDULED);
            assertThat(intent.periodFor(Topic.PT_UNSCHEDULED)).isEqualTo(When.of(period));
            assertThat(intent.who()).isEqualTo(Who.EVERYONE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"이 회원 PT 몇 번 더 받을 수 있어?", "앞으로 레슨 몇 회 받을 수 있나요?", "이분 앞으로 몇 번 더 올 수 있어?",
        "PT 거의 다 썼나?", "이 친구 세션 다 쓴 거야?"})
    void howManyMoreLessonsIsTheBalance(String question) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.topics()).containsExactly(Topic.PT_BALANCE);
        assertThat(intent.certain()).isTrue();
        // 누구의 횟수인지 모르면 회원을 고르라고 한다.
        assertThat(read(question, false).topics()).containsExactly(Topic.PT_BALANCE);
    }

    // ---------------------------------------------------------------- 되묻는 말

    /** 오늘을 모르는 곳에서 날짜를 요일로 어림하거나, 못 알아들은 날짜를 오늘로 답하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"3/4 수업 있어?", "3/4일에 레슨 있나?", "03/04 PT 몇 시야?", "2027/3/4 일정 알려줘", "2027-03-04 일정", "3.4 수업 있어?",
        "3.4(목) PT 일정", "3-4에 예약 있어?", "3/4~3/6 일정 알려줘", "３／４ 수업 있어?", "3월 4일 목요일에 수업 뭐 있어?", "4일에 누가 와?",
        "다음 주 목요일 3/4 수업 있어?", "낼 수업 있어?", "낼은 누가 와?", "글피 일정 알려줘", "이틀 뒤 예약 있어?", "담달 일정 알려줘",
        "다음다음 주 수업 있어?", "다음 다음 주 화요일 예약 알려줘", "지난 한 주 출석 알려줘", "한 주 동안 노쇼 있었어?", "두 달 동안 출석률 알려줘",
        "돌아오는 화요일 수업 뭐 있어?", "다음 주 화요일이랑 수요일에 누가 와?", "이번 주 화요일에 수업 빠졌어?"})
    void aPeriodWeCannotAnswerIsAskedBack(String question) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.topics()).isNotEmpty();
            assertThat(intent.block()).isEqualTo(Block.PERIOD);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT 3/20 남았어?", "수업 1-2회 남았어?", "출석률 1.5배야?", "10:30-11:20 수업", "네 달력 보여줘"})
    void aNumberThatIsNotADateIsLeftAlone(String question) {
        assertThat(CoachLessonLanguage.normalize(question)).doesNotContain("월 ", "일 ").doesNotContain("4달");
    }

    /** 알아보지 못한 이름, 다른 물건, 다른 조건이 있으면 고른 회원이나 전체의 답으로 바꾸지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"김하나 다음 주에 언제 와?", "다음 주 화요일에 김하나 와?", "택배 이번 주에 언제 와?", "이번 주 비 와?", "코치님 내일 언제 와?",
        "다른 코치님 회원들 다음 주에 언제 와?", "언제 와?", "누가 와?", "이번 달에 얼마나 빠졌어?", "이번 달 많이 빠졌어?", "김하나 지난달에 몇 번 빠졌어?",
        "이번 달 매출 몇 번 나왔어?", "다음 주에 누구와 같이 해?", "이번 주에 돌아와?", "다음 주에 못 온대?", "안 나왔어?"})
    void anAmbiguousVisitOrLossIsNotGuessed(String question) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.topics()).isEmpty();
            assertThat(intent.ranking()).isNull();
        }
    }

    /** 하루를 물으며 더한 조건은 여전히 되묻는다. */
    @ParameterizedTest
    @ValueSource(strings = {"다음 주 화요일 김하나 첫 타임이야?", "다음 주 화요일 오전 첫 타임 누구야?", "다음 주 화요일 스케줄 비어 있는 시간 알려줘",
        "다음 주 화요일 일정 취소된 것만 보여줘", "다음 주 화요일 수업 잡힌 거 말고 알려줘", "이번 주 화요일 첫 수업인 회원 누구야?"})
    void anotherConditionOnADayIsStillRefused(String question) {
        assertThat(read(question, true).block()).isEqualTo(Block.PERIOD);
    }

    @ParameterizedTest
    @ValueSource(strings = {"이번 달 제일 많이 안 나온 회원 누구야?", "이번 달 수업 가장 많이 빠진 회원", "김하나가 이번 달 제일 안 나온 회원이야?",
        "이 회원이 제일 안 나온 회원이야?", "이번 달 제일 안 나온 회원 3명", "결석률 최저인 회원", "출석률 저조했던 회원 알려줘"})
    void onlyTheOneComparisonWeHaveIsAnswered(String question) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.ranking()).isNull();
            assertThat(intent.topics()).isEmpty();
            assertThat(intent.block()).isEqualTo(Block.COMPARE);
        }
    }

    @Test
    void aFuturePeriodIsKeptSoTheServiceCanSayItHasNoRecords() {
        assertThat(read("다음 주 출석률 최저인 회원", true).period()).isEqualTo(CoachIntent.Period.NEXT_WEEK);
        assertThat(read("다음 주에 수업 빠진 적 있어?", true).period()).isEqualTo(CoachIntent.Period.NEXT_WEEK);
    }

    @Test
    void aRequestToChangeSomethingIsStillRefused() {
        for (String question : List.of("요번 주 수업 빠진 거 취소해줘", "차주 월요일에 수업 넣어줘", "그분 다음 주 예약 잡아줘", "낼 수업 옮겨줘")) {
            assertThat(read(question, true).block()).as(question).isEqualTo(Block.CHANGE);
        }
    }

    // ---------------------------------------------------------------- 누구인지

    /** 이름은 그대로 남아야 한다. 이름을 부른 질문은 회원을 고르지 않았으면 답하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"김하나님 다음 주에 언제 와?", "김하나 회원 이번 주 수업 잡혀 있어?", "하나 회원님 지난달에 한 번도 안 빠졌어?",
        "김하나 회원 다음 주 화요일에 몇 시에 와?", "김하나 씨 PT 몇 번 더 받을 수 있어?", "김하나 회원 다음 주 일정 안 넣었어?"})
    void aNamedMemberStaysOneNamedMember(String question) {
        assertThat(CoachLessonLanguage.normalize(question)).contains("하나");
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.block()).isNull();
            assertThat(intent.topics()).hasSize(1).doesNotContain(Topic.PT_UNSCHEDULED);
            assertThat(intent.who()).isEqualTo(Who.ONE);
            assertThat(intent.named()).isTrue();
        }
    }

    /** 누가 오는지 말하지 않았으면 고른 회원이다. 전체 일정으로 넓히지 않는다. */
    @Test
    void aVisitWithoutAPersonNeedsTheSelectedMember() {
        for (String question : List.of("다음 주에 언제 와?", "걔 다음 주 수업 언제야?", "그분 이번 주에 와?", "오늘 와?")) {
            assertThat(read(question, false).who()).as(question).isEqualTo(Who.ONE);
            assertThat(read(question, false).named()).as(question).isFalse();
        }
    }

    // ---------------------------------------------------------------- 바꾸지 않는 말

    @ParameterizedTest
    @ValueSource(strings = {"이번 달 살 빠진 적 있어?", "운동 몇 번 빠졌어?", "요번 달 체중 얼마나 빠졌어?", "벤치 몇 번 더 할 수 있어?", "이번 달에 운동 제일 안 나온 회원",
        "PT 받고 3kg 빠졌어?", "PT 받으면서 근육량 어때?", "1/6 식단 알려줘"})
    void anotherSubjectIsReturnedUntouched(String question) {
        assertThat(CoachLessonLanguage.normalize(question)).isSameAs(question);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT 남은 횟수 알려줘", "이번 주 PT 안 잡힌 회원 알려줘", "오늘 일정 알려줘", "이번 달 출석 알려줘", "이번 주 일요일 PT 안 잡혔어?",
        "이번 달 출석률 가장 낮은 회원 알려줘", "PT 일정 제안하는 방법 알려줘", "최근 2주 안 나온 회원 알려줘", "요즘 뜸한 회원 있어?", "결과 안 나온 적 있어?"})
    void theWordsWeAlreadyKnowStayTheSame(String question) {
        assertThat(CoachLessonLanguage.normalize(question)).isEqualToIgnoringCase(question);
    }

    @ParameterizedTest
    @ValueSource(strings = {"담주 월욜에 누가 와?", "다음 주 화요일 예약 취소된 거 빼고 뭐 남았어?", "지난달에 말도 없이 안 온 게 몇 번이야?", "3/4 수업 뭐 있었지?",
        "이번 달에 제일 안 나온 분이 누구시죠?", "차주에 수업 안 넣은 분들 누구더라", "이분 앞으로 수업 몇 번 더 받을 수 있어?"})
    void rewritingTwiceChangesNothingMore(String question) {
        String once = CoachLessonLanguage.normalize(question);
        assertThat(CoachLessonLanguage.normalize(once)).isEqualTo(once);
    }

    /** 띄어쓰기와 덧붙인 문장부호가 달라도 같은 말이다. */
    @Test
    void spacingAndPunctuationDoNotMatter() {
        for (String question : List.of("다음주화요일에 누가와?", "담주 화욜에 누가 와ㅋㅋ", "담 주 화욜에  누가 와 ?!", "담주화욜 누가 와요~")) {
            assertThat(read(question, true).topics()).as(question).containsExactly(Topic.AGENDA);
            assertThat(read(question, true).period()).as(question).isEqualTo(CoachIntent.Day.NEXT_WEEK_TUE);
        }
    }

    /** 가장 긴 질문도 되돌아가며 찾느라 멈추지 않는다. */
    @Test
    void longRepeatedInputIsReadQuickly() {
        long started = System.nanoTime();
        for (String piece : List.of("다음 주", "누구", "수업", "수업 안 ", "몇 번 ", "이번 달에", "안 나온 ", "제일 안 ", "1/", "1-", "가나다", "한 번도 ", "앞으로 ",
            "있는", "와", "예약 하지", "취소된 거 ", "잘 ", "누가 ", "회원님")) {
            for (String tail : List.of("", "다음 주에 누가 와?", "이번 달 몇 번 빠졌어?", "수업 몇 번 더 받을 수 있어?", "!")) {
                CoachLessonLanguage.normalize(piece.repeat((300 - tail.length()) / piece.length()) + tail);
            }
        }
        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L);
    }

    private static CoachIntent read(String question, boolean selected) {
        return CoachIntent.read(question, selected, null, null);
    }
}
