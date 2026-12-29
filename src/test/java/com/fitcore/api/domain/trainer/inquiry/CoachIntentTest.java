package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Block;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Concept;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;
import com.fitcore.api.global.error.exception.BusinessException;

/** 스프링과 DB 없이 질문의 뜻만 확인한다. 이름은 모두 지어낸 것이다. */
class CoachIntentTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        PT 남은 횟수 알려줘                      | PT_BALANCE      | TODAY
        이 회원 피티 몇 번 남았어?                 | PT_BALANCE      | TODAY
        잔여 횟수 확인                           | PT_BALANCE      | TODAY
        오늘 일정 알려줘                          | AGENDA          | TODAY
        다음 주 수업 몇 개야                       | AGENDA          | NEXT_WEEK
        오늘 수업 없어?                          | AGENDA          | TODAY
        다음 PT 언제야?                          | AGENDA          | THIS_WEEK
        이 회원 이번 주 PT 안 잡혔어?              | AGENDA          | THIS_WEEK
        이번 달 출석 어때?                        | ATTENDANCE      | THIS_MONTH
        지난달 노쇼 있었어?                        | ATTENDANCE      | LAST_MONTH
        이번 달 PT 몇 번 했어?                    | ATTENDANCE      | THIS_MONTH
        이번 달 운동 며칠 했어?                    | WORKOUT_DATES   | THIS_MONTH
        오늘까지 이번 달 운동한 날                  | WORKOUT_DATES   | THIS_MONTH
        이 회원 최근 2주 운동 안 했어?              | WORKOUT_DATES   | LAST_14_DAYS
        벤치 많이 늘었어?                         | BENCH_TREND     | LAST_3_MONTHS
        벤치프레스 최고 기록 보여줘                  | BENCH_TREND     | LAST_3_MONTHS
        벤치 정체기야?                           | PLATEAU         | LAST_3_MONTHS
        벤치가 안 늘어                           | PLATEAU         | LAST_3_MONTHS
        볼륨이 정체됐어?                          | PLATEAU         | LAST_3_MONTHS
        이번 주 칼로리 적자 얼마야                   | CALORIE_DEFICIT | THIS_WEEK
        단백질 목표 달성했어?                      | PROTEIN_GOAL    | THIS_WEEK
        오늘 단백질 얼마나 남았어?                   | PROTEIN_GOAL    | TODAY
        체중 정체기야?                           | BODY_TREND      | LAST_3_MONTHS
        이번 달 살 빠졌어?                        | BODY_TREND      | THIS_MONTH
        단백질 섭취량 목표 채웠어?                   | PROTEIN_GOAL    | THIS_WEEK
        이번 달 PT 몇 번 빠졌어?                   | ATTENDANCE      | THIS_MONTH
        이번 주는 회원 출석 어때?                   | ATTENDANCE      | THIS_WEEK
        이번 달 몸무게 줄었어?                      | BODY_TREND      | THIS_MONTH
        PT 예약은 어떻게 해?                      | GUIDE           | TODAY
        남은 횟수 확인하는 방법                     | GUIDE           | TODAY
        """)
    void readsOneClearQuestionAboutTheSelectedMember(String question, Topic topic, Period period) {
        CoachIntent intent = read(question, true);
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(topic);
        assertThat(intent.periodFor(topic)).isEqualTo(period);
    }

    /** 회원을 골라 둔 상태여도 "어떤 회원"을 찾는 질문은 전체를 본다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 주 PT 안 잡힌 회원 알려줘              | PT_UNSCHEDULED | THIS_WEEK
        다음 주 예약 없는 회원 누구야                | PT_UNSCHEDULED | NEXT_WEEK
        PT 미예약 회원                           | PT_UNSCHEDULED | THIS_WEEK
        최근 2주 동안 운동 안 한 회원 알려줘         | INACTIVE       | LAST_14_DAYS
        2주 넘게 운동 안 한 회원                   | INACTIVE       | LAST_14_DAYS
        요즘 뜸한 회원 있어?                       | INACTIVE       | LAST_14_DAYS
        운동 기록 없는 사람                        | INACTIVE       | LAST_14_DAYS
        2주 넘게 출석 없는 회원                    | INACTIVE       | LAST_14_DAYS
        """)
    void readsRosterQuestions(String question, Topic topic, Period period) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = read(question, selected);
            assertThat(intent.topics()).containsExactly(topic);
            assertThat(intent.periodFor(topic)).isEqualTo(period);
            assertThat(intent.who()).isEqualTo(Who.EVERYONE);
        }
    }

    /** 이름을 부른 질문은 한 사람 이야기다. 앞의 "동안"을 "안 한"으로 읽지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"가나다 회원 운동 안 했어?", "최근 2주 동안 가나다 회원 운동 했어?", "가나다님 운동 며칠 했어",
        "운동하는 동안 가나다 회원 운동 며칠 했어"})
    void aNamedMemberIsNeverReadAsTheWholeRoster(String question) {
        CoachIntent intent = read(question, true);
        assertThat(intent.topics()).containsExactly(Topic.WORKOUT_DATES);
        assertThat(intent.who()).isEqualTo(Who.ONE);
        assertThat(intent.named()).isTrue();
        assertThat(intent.toString()).doesNotContain("가나다", "했어");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        PT 어때?                    | PT      | PT_BALANCE,PT_UNSCHEDULED,AGENDA,ATTENDANCE
        이 회원 PT 어때?              | PT      | PT_BALANCE,AGENDA,ATTENDANCE
        운동 어때?                    | WORKOUT | INACTIVE,ATTENDANCE,WORKOUT_DATES
        벤치 어때?                    | BENCH   | BENCH_TREND,PLATEAU
        칼로리 어때?                   | ENERGY  | CALORIE_DEFICIT
        식단 어때?                    | ENERGY  | CALORIE_DEFICIT,PROTEIN_GOAL
        남은 PT 일정 알려줘            | PT,REMAINING,SCHEDULE | PT_BALANCE,AGENDA
        단백질이랑 체중 알려줘           | PROTEIN,BODY          | PROTEIN_GOAL,BODY_TREND
        """)
    void anUnclearQuestionBecomesConceptsAndCandidates(String question, String concepts, String topics) {
        CoachIntent intent = read(question, true);
        assertThat(intent.certain()).isFalse();
        assertThat(intent.block()).isNull();
        assertThat(intent.concepts()).extracting(Enum::name).containsExactly(concepts.split(","));
        assertThat(intent.topics()).extracting(Enum::name).containsExactly(topics.split(","));
    }

    /** 계획기와 약속한 낱말이다. 늘리면 계획기의 허용 목록도 함께 고쳐야 한다. */
    @Test
    void theConceptVocabularyIsClosed() {
        assertThat(Concept.values()).extracting(Enum::name).containsExactlyInAnyOrder("PT", "REMAINING", "SCHEDULE",
            "UNBOOKED", "WORKOUT", "INACTIVE", "ATTENDANCE", "BENCH", "TREND", "PLATEAU", "ENERGY", "DEFICIT", "PROTEIN",
            "TARGET", "BODY", "GUIDE");
        assertThat(Topic.values()).extracting(Enum::name).containsExactlyInAnyOrder("GUIDE", "UNKNOWN", "PT_BALANCE",
            "PT_UNSCHEDULED", "INACTIVE", "AGENDA", "ATTENDANCE", "WORKOUT_DATES", "BENCH_TREND", "PLATEAU",
            "CALORIE_DEFICIT", "PROTEIN_GOAL", "BODY_TREND");
        assertThat(Period.values()).extracting(Enum::name).containsExactlyInAnyOrder("TODAY", "THIS_WEEK", "NEXT_WEEK",
            "THIS_MONTH", "LAST_MONTH", "LAST_14_DAYS", "LAST_3_MONTHS");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        내일 일정 알려줘                | PERIOD
        지난주 운동 며칠 했어?           | PERIOD
        최근 한 달 체중 변화            | PERIOD
        다음 2주 일정                  | PERIOD
        다다음 주 PT 일정              | PERIOD
        지지난달 출석                  | PERIOD
        5월 출석                      | PERIOD
        금요일 일정                    | PERIOD
        이번 달이랑 지난달 출석 비교      | PERIOD
        스쿼트 정체야?                 | LIFT
        하체 운동 며칠 했어?            | LIFT
        요즘 정체기야?                 | SUBJECT
        많이 성장했어?                 | SUBJECT
        내일 PT 예약해줘               | CHANGE
        PT 1회 차감해 주세요            | CHANGE
        오늘 수업 취소해줘              | CHANGE
        루틴 짜줘                     | CHANGE
        """)
    void neverAnswersADifferentPeriodLiftOrAction(String question, Block block) {
        assertThat(read(question, true).block()).isEqualTo(block);
    }

    /** 띄어쓰기를 지우고 읽으므로 낱말 경계에서 생기는 가짜 말을 막아야 한다. */
    @ParameterizedTest
    @ValueSource(strings = {"오늘 어때?", "gpt가 뭐야", "하늘 고마워", "마늘 어디 있어", "매출 알려줘", "오늘 날씨", "안녕하세요", "ㅁㄴㅇㄹ", "?!"})
    void unrelatedTextMatchesNothing(String question) {
        CoachIntent intent = read(question, true);
        assertThat(intent.topics()).isEmpty();
        assertThat(intent.concepts()).isEmpty();
        assertThat(intent.block()).isNull();
    }

    @Test
    void joinedWordsAreNotMistakenForPeople() {
        assertThat(read("출석 기록이 분명 있는데", true).who()).isEqualTo(Who.UNSAID);
        assertThat(read("하나의 일정", true).who()).isEqualTo(Who.UNSAID);
        assertThat(read("언제 수업", true).who()).isEqualTo(Who.UNSAID);
        assertThat(read("이번 주 내 수업", true).who()).isEqualTo(Who.TRAINER);
    }

    @Test
    void joinedWordsAreNotMistakenForPeriods() {
        assertThat(read("회원이 달성한 단백질 목표", true).period()).isNull();
        assertThat(read("이번 달성률 단백질", true).period()).isNull();
        assertThat(read("12주 동안 출석", true).block()).isEqualTo(Block.PERIOD);
        assertThat(read("출석 모두 주세요", true).period()).isNull();
    }

    // ---------------------------------------------------------------- 이어 묻기

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        그럼 지난달은?          | ATTENDANCE | LAST_MONTH
        이번 달은 어때?         | ATTENDANCE | THIS_MONTH
        최근 3개월로 보여줘      | ATTENDANCE | LAST_3_MONTHS
        그럼 이 회원은?         | ATTENDANCE | THIS_WEEK
        단백질은?              | PROTEIN_GOAL | THIS_WEEK
        그럼 체중 변화는?       | BODY_TREND | THIS_WEEK
        체중 변화 알려줘        | BODY_TREND | LAST_3_MONTHS
        """)
    void aShortFollowUpContinuesTheLastTopicOrPeriod(String question, Topic topic, Period period) {
        CoachIntent intent = CoachIntent.read(question, true, Topic.ATTENDANCE, Period.THIS_WEEK);
        assertThat(intent.topics()).containsExactly(topic);
        assertThat(intent.periodFor(topic)).isEqualTo(period);
    }

    @Test
    void aNewSubjectIsNotAnsweredWithTheLastTopic() {
        for (String question : List.of("지난달 매출은?", "그럼 날씨는?", "지난달 식비 알려줘", "?")) {
            assertThat(CoachIntent.read(question, true, Topic.ATTENDANCE, Period.THIS_WEEK).topics()).as(question).isEmpty();
        }
        assertThat(CoachIntent.read("그럼 지난주는?", true, Topic.ATTENDANCE, Period.THIS_WEEK).block())
            .isEqualTo(Block.PERIOD);
    }

    @ParameterizedTest
    @EnumSource(value = Topic.class, names = {"GUIDE", "UNKNOWN"})
    void aGuideOrClarificationLeavesNothingToContinue(Topic last) {
        assertThat(CoachIntent.read("그럼 지난달은?", true, last, Period.TODAY).topics()).isEmpty();
        assertThat(CoachIntent.read("단백질은?", true, last, Period.TODAY).period()).isNull();
    }

    @Test
    void anInheritedNextWeekIsNotAppliedToPastRecords() {
        assertThat(CoachIntent.read("단백질은?", true, Topic.AGENDA, Period.NEXT_WEEK).period()).isNull();
        assertThat(CoachIntent.read("다음 주 단백질은?", true, null, null).period()).isEqualTo(Period.NEXT_WEEK);
    }

    // ---------------------------------------------------------------- 정해진 값

    /** 되물을 때 권한 질문을 그대로 눌렀는데 또 되물으면 안 된다. */
    @ParameterizedTest
    @EnumSource(value = Topic.class, mode = EnumSource.Mode.EXCLUDE, names = "UNKNOWN")
    void everySuggestedQuestionIsUnderstood(Topic topic) {
        CoachIntent intent = read(topic.sample, true);
        assertThat(intent.topics()).containsExactly(topic);
        assertThat(intent.certain()).isTrue();
        assertThat(intent.block()).isNull();
        assertThat(intent.periodFor(topic)).isEqualTo(topic.usual);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "attendance", "ATTENDANCE ", "0", "SECRET"})
    void contextValuesMustMatchExactlyAndAreNotEchoed(String value) {
        assertThatThrownBy(() -> Topic.of(value)).isInstanceOf(BusinessException.class)
            .hasMessageNotContaining("SECRET");
        assertThatThrownBy(() -> Period.of(value)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> Topic.of(null)).isInstanceOf(BusinessException.class);
    }

    /** 가장 긴 질문도 되돌아가며 찾느라 멈추지 않는다. */
    @Test
    void longRepeatedInputIsReadQuickly() {
        Set<Block> seen = EnumSet.noneOf(Block.class);
        long started = System.nanoTime();
        for (String piece : List.of("안", "그럼", "칼로리", "운동을", "가 ", "1", "예약을좀", "없가")) {
            CoachIntent intent = CoachIntent.read(piece.repeat(300 / piece.length()), true, Topic.AGENDA, Period.TODAY);
            if (intent.block() != null) seen.add(intent.block());
        }
        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L);
        assertThat(seen).doesNotContain(Block.CHANGE);
    }

    private static CoachIntent read(String question, boolean selected) {
        return CoachIntent.read(question, selected, null, null);
    }
}
