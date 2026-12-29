package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Block;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Concept;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;

/** 기록을 묻는 여러 표현이 맞는 주제로 읽히는지, 뜻이 하나가 아닌 말은 그대로 되묻는지 본다. 질문은 모두 지어낸 것이다. */
class CoachRecordLanguageTest {

    // ---------------------------------------------------------------- 고른 회원의 기록

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 달 먹은 양이 목표 열량보다 많아?         | CALORIE_DEFICIT | THIS_MONTH
        오늘 식사 열량 합계 보여줘                  | CALORIE_DEFICIT | TODAY
        지난달 하루 칼로리 목표를 넘긴 날이 있어?       | CALORIE_DEFICIT | LAST_MONTH
        칼로리 타깃이 얼마로 되어 있어?              | CALORIE_DEFICIT | THIS_WEEK
        최근 3개월 섭취한 kcal 알려줘               | CALORIE_DEFICIT | LAST_3_MONTHS
        이번 주 총 칼로리 확인해줘                  | CALORIE_DEFICIT | THIS_WEEK
        오늘 칼로리 오버했어?                      | CALORIE_DEFICIT | TODAY
        박두리 회원 이번 주 식단 칼로리 어때?          | CALORIE_DEFICIT | THIS_WEEK
        칼로리 말고 단백질만 보여줘                  | PROTEIN_GOAL    | THIS_WEEK
        이번 달 단백 얼마나 먹었어?                 | PROTEIN_GOAL    | THIS_MONTH
        살이 조금씩 빠지고 있어?                    | BODY_TREND      | LAST_3_MONTHS
        이번 달 살 다시 쪘나?                      | BODY_TREND      | THIS_MONTH
        이번 달 몇 킬로 뺐어?                      | BODY_TREND      | THIS_MONTH
        최근 3개월 근육은 좀 붙었어?                 | BODY_TREND      | LAST_3_MONTHS
        지방 많이 빠졌어?                         | BODY_TREND      | LAST_3_MONTHS
        지난달 근손실 왔어?                        | BODY_TREND      | LAST_MONTH
        InBody 결과 알려줘                       | BODY_TREND      | LAST_3_MONTHS
        벤치 말고 체중 변화 알려줘                   | BODY_TREND      | LAST_3_MONTHS
        벤프 마지막으로 한 날 알려줘                  | BENCH_TREND     | LAST_3_MONTHS
        벤치 언제 했어?                           | BENCH_TREND     | LAST_3_MONTHS
        지난달 벤치 몇 번 했어?                     | BENCH_TREND     | LAST_MONTH
        벤치 몇 킬로 들어?                        | BENCH_TREND     | LAST_3_MONTHS
        벤치프레스 맥스 보여줘                      | BENCH_TREND     | LAST_3_MONTHS
        3개월 동안 늘었나 벤치프레스?                 | BENCH_TREND     | LAST_3_MONTHS
        벤치 무게 떨어졌어?                        | BENCH_TREND     | LAST_3_MONTHS
        체중 말고 벤치 추이                        | BENCH_TREND     | LAST_3_MONTHS
        3개월 동안 안 늘었지 벤치?                   | PLATEAU         | LAST_3_MONTHS
        벤치 막혔어?                             | PLATEAU         | LAST_3_MONTHS
        벤치가 더 안 올라                          | PLATEAU         | LAST_3_MONTHS
        벤치 답보 상태야?                         | PLATEAU         | LAST_3_MONTHS
        스쿼트 말고 벤치 정체야?                     | PLATEAU         | LAST_3_MONTHS
        덤벨 벤치 말고 벤치프레스 정체야?              | PLATEAU         | LAST_3_MONTHS
        이 회원 이번 주 쉬었어?                     | WORKOUT_DATES   | THIS_WEEK
        요즘 계속 쉬고 있어?                       | WORKOUT_DATES   | THIS_MONTH
        최근 2주 운동 자주 빠졌어?                   | WORKOUT_DATES   | LAST_14_DAYS
        """)
    void anotherWayToSayItIsReadAsTheSameRecord(String question, Topic topic, Period period) {
        CoachIntent intent = read(question);
        assertThat(intent.block()).isNull();
        assertThat(intent.certain()).isTrue();
        assertThat(intent.topics()).containsExactly(topic);
        assertThat(intent.periodFor(topic)).isEqualTo(period);
    }

    /** 총소모, 조언, 음식 하나, 두 가지 질문, 회원 찾기는 적자로 읽지 않고 모델에도 적자를 물었다고 보내지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"오늘 태운 칼로리가 목표보다 많아?", "소모 칼로리랑 섭취 칼로리 비교해줘", "유지 칼로리가 목표보다 높아?",
        "하루 칼로리 목표는 얼마가 적정해?", "저칼로리 식단 추천해줘", "칼로리 얼마나 먹어야 목표에 맞아?", "김밥 몇 칼로리야?",
        "식단 칼로리는 어떻게 계산되나요?", "탄수화물 칼로리 목표 넘었어?", "칼로리랑 단백질 목표 채웠어?", "칼로리 목표 넘긴 회원 있어?", "칼로리 어때?",
        "목표 칼로리 더 줄일까?", "내 칼로리 목표 얼마야?"})
    void anEnergyQuestionWithAnotherMeaningIsStillAskedBack(String question) {
        CoachIntent intent = read(question);
        assertThat(intent.certain()).isFalse();
        assertThat(intent.concepts()).contains(Concept.ENERGY).doesNotContain(Concept.DEFICIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"몇 살이야?", "살 빼려면 어떤 운동이 좋아?", "닭가슴살 더 먹었어?", "근육통 심해?", "근육 늘리는 운동 추천해줘",
        "살 많이 뺀 회원 있어?", "단백뇨가 있대", "세트 사이에 얼마나 쉬었어?"})
    void aWordThatOnlyLooksLikeARecordIsNotOne(String question) {
        CoachIntent intent = read(question);
        assertThat(intent.topics()).doesNotContain(Topic.BODY_TREND, Topic.PROTEIN_GOAL);
        assertThat(intent.certain()).isFalse();
    }

    // ---------------------------------------------------------------- 답할 수 없는 종목과 기간

    /** 벤치프레스나 전체 운동으로 바꿔 답하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"벤치프레스 빼고 데드는 늘었어?", "벤치는 제외하고 숄더프레스 정체야?", "벤치가 아니라 레그프레스 무게 알려줘",
        "벤치 말고 다른 종목 정체야?", "벤치 말고 볼륨은 정체야?", "벤치 빼고 운동 며칠 했어?", "스쾃 볼륨 정체야?", "체스트 프레스 볼륨 늘었어?",
        "덤벨 벤치 정체야?", "인클라인 벤치프레스 최고 기록", "스미스 머신 벤치 늘었어?", "힙 쓰러스트 운동 며칠 했어?",
        "가슴 운동 며칠 했어?", "유산소 운동 몇 번 했어?"})
    void anotherLiftIsRefusedInsteadOfAnsweredWithBench(String question) {
        CoachIntent intent = read(question);
        assertThat(intent.topics()).isEmpty();
        assertThat(intent.block()).isEqualTo(Block.LIFT);
    }

    /** 최근 한 주는 월요일부터인 이번 주가 아니다. */
    @ParameterizedTest
    @ValueSource(strings = {"최근 한 주 운동 며칠 했어?", "지난 한 주 칼로리 목표 넘겼어?", "한 주 동안 단백질 얼마나 먹었어?"})
    void oneWeekIsNotReadAsThisWeek(String question) {
        assertThat(read(question).block()).isEqualTo(Block.PERIOD);
    }

    @Test
    void changingOrLearningHowIsNotARecordQuestion() {
        assertThat(read("목표 칼로리 2000으로 바꿔줘").block()).isEqualTo(Block.CHANGE);
        assertThat(read("벤치 말고 스쿼트로 루틴 짜줘").block()).isEqualTo(Block.CHANGE);
        assertThat(read("목표 칼로리 설정하는 방법").topics()).containsExactly(Topic.GUIDE);
    }

    // ---------------------------------------------------------------- 회원 찾기

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        2주 내내 쉬는 회원 있어?          | LAST_14_DAYS
        이번 달 쭉 쉰 사람 알려줘          | THIS_MONTH
        최근 3개월 동안 쉬고 있던 회원은?    | LAST_3_MONTHS
        이번 달 운동 빼먹은 회원 누구야?     | THIS_MONTH
        운동 계속 거르는 고객 있나요?       | LAST_14_DAYS
        """)
    void restingMembersAreTheInactiveOnes(String question, Period period) {
        for (boolean selected : new boolean[] {true, false}) {
            CoachIntent intent = CoachIntent.read(question, selected, null, null);
            assertThat(intent.topics()).containsExactly(Topic.INACTIVE);
            assertThat(intent.certain()).isTrue();
            assertThat(intent.who()).isEqualTo(Who.EVERYONE);
            assertThat(intent.periodFor(Topic.INACTIVE)).isEqualTo(period);
        }
    }

    /** 반대말을 물었는데 쉰 회원의 명단을 주지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"2주 동안 운동 안 쉰 회원 알려줘", "운동 쉬지 않은 회원 있어?", "이번 달 운동 한 번도 안 빠진 회원", "누가 안 쉬었어?",
        "2주 동안 나온 회원 알려줘"})
    void membersWhoKeptTrainingAreNeverListedAsInactive(String question) {
        for (boolean selected : new boolean[] {true, false}) {
            assertThat(CoachIntent.read(question, selected, null, null).topics()).doesNotContain(Topic.INACTIVE);
        }
    }

    // ---------------------------------------------------------------- 다른 기능

    /** 수업, 예약, 출석, 회원 비교, 사용법과 이미 아는 말은 한 글자도 바꾸지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"이번 주 PT 안 잡힌 회원 알려줘", "지난달 수업 몇 번 빠졌어?", "필라테스 수업 언제야?", "유산소 운동 수업 예약 있어?",
        "수업 쉬는 회원 알려줘", "한 주 동안 출석 알려줘", "이번 달 출석률 가장 낮은 회원", "최근 중량이 정체된 회원 찾아줘", "식단 기록하는 방법",
        "코멘트가 안 보여요", "벤치 정체야?", "이번 주 칼로리 적자", "단백질 목표 달성했어?", "최근 2주 동안 운동 안 한 회원", "안녕하세요"})
    void everythingElseIsLeftAsItIs(String question) {
        assertThat(CoachRecordLanguage.normalize(question)).isEqualTo(question.toLowerCase(Locale.ROOT));
    }

    /** 가장 긴 질문도 되돌아가며 찾느라 멈추지 않는다. */
    @Test
    void longRepeatedInputIsReadQuickly() {
        long started = System.nanoTime();
        for (String piece : List.of("살 좀 ", "살 ", "운동 안 ", "벤치 ", "벤치 말", "칼로리 ", "목표칼로리", "근육 더 안 ", "안 쉬", "동안 늘", "키로 더 ", " . ")) {
            read(piece.repeat(300 / piece.length()));
        }
        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L);
    }

    private static CoachIntent read(String question) {
        return CoachIntent.read(question, true, null, null);
    }
}
