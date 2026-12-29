package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;

/**
 * 질문을 목록의 기본형으로 다시 적는지, 목록에 없는 글자를 내보내지 않는지 확인한다. 이름은 모두 지어낸 것이다.
 *
 * <p>여기의 목록은 활용과 조사를 보려고 만든 것이고 실제 목록(/coach_terms.txt)이 아니다.
 */
class CoachTermsTest {
    private static final List<String> VOCABULARY = List.of(("회원 고객 트레이너 선생님 PT 수업 일정 예약 스케줄 운동 벤치프레스 체중 체지방 단백질 칼로리"
        + " 적자 목표 식단 기록 추이 변화 정체 중량 출석 출석률 불참 노쇼 횟수 루틴 코멘트 참여코드 방법 화면 사용법"
        + " 오늘 내일 매일 모레 어제 이번 다음 지난 이번주 다음주 지난주 이번달 지난달 최근 요즘 두주 석달 주말 월요일 화요일 수요일 금요일"
        + " 주 달 번 시 명 날 때 뒤 이 그 내 우리 몇 누구 언제 뭐 어디 어떻게 얼마나 가장 많이 자주 다른 전체 아직 벌써 왜 더 잘 살 꾸준히"
        + " 안 못 않다 말다 부터 까지 보다 그럼 그리고 하나 하늘"
        + " 하다 되다 있다 없다 남다 오다 나오다 가다 보다 주다 받다 잡다 잡히다 빠지다 찌다 늘다 줄다 오르다 낮다 높다 많다 쉬다 넘다"
        + " 알려주다 알리다 보여주다 보내다 채우다 먹다 바꾸다 묻다 쉽다 낫다 어떻다 제안하다 취소하다 멈추다 쓰다 모르다 만들다 싶다 지나다"
        + " 나다 아니다 비다 끝나다 공유 저장 초대 취소 시간 키로 며칠")
        .split(" "));
    private static final CoachTerms TERMS = new CoachTerms(VOCABULARY);

    private static String read(String question) {
        return String.join(" ", TERMS.terms(question));
    }

    private static CoachTerms with(String... vocabulary) {
        return new CoachTerms(List.of(vocabulary));
    }

    // ---------------------------------------------------------------- 조사와 어미

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        오늘 수업이 몇 시에 있나요?             | 오늘 수업 몇 시 있다
        회원님들의 이번 주 일정을 보여주세요       | 회원 이번주 일정 보여주다
        다음 주 월요일에는 누가 와요?             | 다음주 월요일 누구 오다
        지난달에 출석률이 가장 낮았던 회원은 누구였죠 | 지난달 출석률 가장 낮다 회원 누구
        단백질 목표는 채웠는지 알려 주실래요?       | 단백질 목표 채우다 알려주다
        체중이 얼마나 늘었습니까                | 체중 얼마나 늘다
        벤치프레스 중량이 멈췄어요               | 벤치프레스 중량 멈추다
        코멘트는 어떻게 보내면 되나요             | 코멘트 어떻게 보내다 되다
        오신 회원이랑 오실 회원                 | 오다 회원 오다 회원
        수업을 받으시는 고객님은 몇 명인가요        | 수업 받다 고객 몇 명
        일정을 바꿔도 돼요?                    | 일정 바꾸다 되다
        """)
    void stripsParticlesAndRestoresTheDictionaryForm(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    /** 규칙 활용과 불규칙 활용. 앞이 목록의 낱말이고 뒤가 질문에 나오는 꼴이다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        하다   | 해요 했어 하는데 했는지 합니까 하면 하셨어요 하세요 했었나요 하였다 할까요 하겠습니다
        되다   | 돼요 됐어 되어요 됩니다 되나요 되면
        오다   | 와요 왔어요 오나요 옵니까 오셨나요 오면 올까
        보다   | 봐요 봤어 보면 봅시오 보셨어요 보고
        빠지다 | 빠졌어 빠져요 빠지네요 빠집니다 빠지면 빠지고
        줄다   | 줄었어 주나요 주네 줍니까 줄면 줄고
        남다   | 남았어요 남나요 남습니까 남으면 남고 남음
        낮다   | 낮아요 낮네 낮으면 낮습니다
        오르다 | 올랐어 올라요 오르면 오르네요
        쓰다   | 썼어 써요 쓰면 씁니다
        바꾸다 | 바꿨어 바꿔요 바꾸면
        쉽다   | 쉬워요 쉬웠어 쉬우면 쉽네요
        낫다   | 나아요 나았어 나으면 낫네요
        묻다   | 물었어 물어요 물으면 묻네요
        따르다 | 따라요 따랐어 따르면
        잡다   | 잡아요 잡았어 잡으면
        어떻다 | 어때요 어땠어요 어떠니
        없다   | 없어요 없었나요 없네 없으면 없습니까
        """)
    void readsRegularAndIrregularConjugation(String verb, String forms) {
        CoachTerms terms = with(verb);
        for (String form : forms.split(" ")) assertThat(terms.terms(form)).as(form).containsExactly(verb);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        하다 | 하는 한 할 하던 하신 했던
        줄다 | 주는 준 줄 줄던
        남다 | 남는 남은 남을 남던
        쉽다 | 쉬운 쉬울
        낫다 | 나은
        없다 | 없는 없을 없던
        """)
    void readsModifiersOnlyBeforeWhatTheyModify(String verb, String forms) {
        CoachTerms terms = with(verb, "회원");
        for (String form : forms.split(" ")) {
            assertThat(terms.terms(form)).as(form).isEmpty();
            if (!form.equals("나은")) assertThat(terms.terms(form + " 회원")).as(form).containsExactly(verb, "회원");
        }
        assertThat(with("낫다", "회원").terms("나은 회원")).as("사람 이름일 수 있다").isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        월요일부터 수요일까지 일정      | 월요일 부터 수요일 까지 일정
        지난달보다 체중이 늘었어?      | 지난달 보다 체중 늘다
        """)
    void keepsParticlesThatChangeTheRange(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    @Test
    void refusesInsteadOfDroppingARangeItCannotWrite() {
        CoachTerms terms = with("월요일", "수요일", "지난달", "체중", "늘다", "일정");
        assertThat(terms.terms("월요일 일정")).containsExactly("월요일", "일정");
        assertThat(terms.terms("월요일부터 일정")).isEmpty();
        assertThat(terms.terms("월요일~수요일 일정")).isEmpty();
        assertThat(terms.terms("지난달보다 체중 늘었어")).isEmpty();
        assertThat(terms.terms("지난달 체중 늘었어")).containsExactly("지난달", "체중", "늘다");
    }

    // ---------------------------------------------------------------- 부정

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 주에 안 온 회원           | 이번주 안 오다 회원
        이번 주에 못 온 회원           | 이번주 못 오다 회원
        예약을 하지 않은 회원          | 예약 하다 않다 회원
        예약하지는 않았던 회원          | 예약 하다 않다 회원
        운동 안 하고 있는 회원         | 운동 안 하다 있다 회원
        체중이 늘지 않아요            | 체중 늘다 않다
        수업 없는 회원              | 수업 없다 회원
        벤치 말고 체중 추이           | 벤치프레스 말다 체중 추이
        취소하지 마세요              | 취소하다 말다
        아직 안 잡힌 수업            | 아직 안 잡히다 수업
        """)
    void keepsEveryNegation(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    @Test
    void writesTheSameDenialWithWhicheverWordIsListed() {
        assertThat(with("운동", "하다", "회원", "안").terms("운동하지 않은 회원")).containsExactly("운동", "안", "하다", "회원");
        assertThat(with("운동", "하다", "회원", "않다").terms("운동 안 한 회원")).containsExactly("운동", "하다", "않다", "회원");
        assertThat(with("수업", "오다", "회원", "못").terms("수업 오지 못한 회원")).containsExactly("수업", "못", "오다", "회원");
    }

    @Test
    void neverDropsADenialThatCannotBeWritten() {
        CoachTerms terms = with("운동", "하다", "회원", "벤치프레스", "체중", "예약");
        assertThat(terms.terms("운동 한 회원")).containsExactly("운동", "하다", "회원");
        assertThat(terms.terms("운동 안 한 회원")).isEmpty();
        assertThat(terms.terms("운동하지 않은 회원")).isEmpty();
        assertThat(terms.terms("운동 못 한 회원")).isEmpty();
        assertThat(terms.terms("벤치 말고 체중")).isEmpty();
        assertThat(terms.terms("예약 없이 운동한 회원")).isEmpty();
    }

    /** "동안"의 안은 부정이 아니다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        두 주 동안 온 회원    | 두주 오다 회원
        두주동안온회원        | 두주 오다 회원
        두주동안안온회원       | 두주 안 오다 회원
        """)
    void doesNotInventADenial(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    // ---------------------------------------------------------------- 띄어쓰기, 입말, 오타

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번주운동안한회원알려줘       | 이번주 운동 안 하다 회원 알려주다
        오늘피티몇시야               | 오늘 PT 몇 시
        출석률가장낮은회원누구야        | 출석률 가장 낮다 회원 누구
        다음주월요일일정있어           | 다음주 월요일 일정 있다
        벤치 프레스 중량변화 어때       | 벤치프레스 중량 변화 어떻다
        참여 코드 보내는방법           | 참여코드 보내다 방법
        살빠졌어?                   | 살 빠지다
        그회원은수업몇번남았어          | 그 회원 수업 몇 번 남다
        """)
    void splitsCompoundsAndMissingSpaces(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        낼 피티 누구 있냐ㅋㅋ          | 내일 PT 누구 있다
        담주 월욜 스케쥴 좀            | 다음주 월요일 스케줄
        담 주 월수금 수업 있어?         | 다음주 월요일 수요일 금요일 수업 있다
        요번주 젤 많이 빠진 회원        | 이번주 가장 많이 빠지다 회원
        걔 요새 운동 해?              | 그 회원 요즘 운동 하다
        회원 초대? 아 그냥 수업 언젠지    | 회원 초대 수업 언제
        아 그냥 수업 언젠지            | 수업 언제
        이번달 몇% 출석했어            |
        운동 안 한 지 두 주 넘은 분      | 운동 안 하다 두주 넘다 회원
        수업 온 적 없는 사람           | 수업 오다 없다 회원
        수업 온 적 없는 회원            | 수업 오다 없다 회원
        """)
    void readsColloquialWords(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms == null ? "" : terms);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        오늘 수업 잇어요?             | 오늘 수업 있다
        예약 업는 회원               | 예약 없다 회원
        이번주 운동 않한 회원          | 이번주 운동 안 하다 회원
        운동 하지 안은 회원           | 운동 하다 않다 회원
        예약 됬나요                  | 예약 되다
        수업 몇번 남앗어              | 수업 몇 번 남다
        메주 수업                    |
        회원는 언제 왓어              | 회원 언제 오다
        수업 잇는대 회원 몇 번 정도 왓어   | 수업 있다 회원 몇 번 오다
        """)
    void readsMisspellingsThatSoundTheSame(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms == null ? "" : terms);
    }

    /** 한 글자만 다른 말은 뜻이 다른 낱말일 수 있어 비슷하다고 고치지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"식당 예약", "수입 알려줘", "메일 보여줘", "네일 예약", "인정 알려줘", "회언 알려줘", "주가 알려줘"})
    void neverCorrectsToADifferentWord(String question) {
        assertThat(TERMS.terms(question)).isEmpty();
    }

    /** 여러 규칙이 함께 걸리는 말. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        이번 달에 수업 제일 많이 빠진 회원이 누구예요?   | 이번달 수업 가장 많이 빠지다 회원 누구
        이 회원 지난주보다 살 빠졌나?               | 이 회원 지난주 보다 살 빠지다
        수업 언제 와 내일?                        | 수업 언제 오다 내일
        내일 비어 있는 시간 알려줘                  | 내일 비다 있다 시간 알려주다
        회원이 식단 공유하려면 어떻게 해야 돼?         | 회원 식단 공유 하다 어떻게 하다 되다
        운동 기록 저장이 안 돼요                   | 운동 기록 저장 안 되다
        PT 남은 횟수 얼마 안 남은 회원 누구야         | PT 남다 횟수 얼마나 안 남다 회원 누구
        예약 안잡혀있는 회원들 좀 보여줄래            | 예약 안 잡히다 있다 회원 보여주다
        단백질 목표 못 채운 날이 며칠이야            | 단백질 목표 못 채우다 날 며칠
        중량이 안 늘고 있는 회원                   | 중량 안 늘다 있다 회원
        다음주엔 수업이 하나도 없는 회원?            | 다음주 수업 하나 없다 회원
        이번 주랑 다음 주 일정                    | 이번주 다음주 일정
        이번주 아니고 다음주 일정                   | 이번주 아니다 다음주 일정
        회원 초대 방법이 궁금합니다                 | 회원 초대 방법
        운동 쉬고있는 회원 있나 오늘                | 운동 쉬다 있다 회원 있다 오늘
        이번 달 출석 안한 회원이 있을까요            | 이번달 출석 안 하다 회원 있다
        우리 회원 중에 요즘 안 나오는 분 있어요?      | 우리 회원 요즘 안 나오다 회원 있다
        수업 있는 날이 언제였더라?                  | 수업 있다 날 언제
        기록이 없으면 어떻게 되는 거예요             | 기록 없다 어떻게 되다
        벤치 몇 키로까지 올랐어                    | 벤치프레스 몇 키로 까지 오르다
        회원님은 이번주에 몇번이나 오셨죠            | 회원 이번주 몇 번 오다
        오늘 취소된 수업 말고 뭐 있어               | 오늘 취소 되다 수업 말다 뭐 있다
        """)
    void readsWholeQuestions(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    // ---------------------------------------------------------------- 이어 묻는 말

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        그럼 지난달은?         | 그럼 지난달
        수요일은 누구야?        | 수요일 누구
        그 회원은요?           | 그 회원
        다음 주는 어때          | 다음주 어떻다
        왜 안 왔대?            | 왜 안 오다
        그리고 몇 번 남았어?     | 그리고 몇 번 남다
        내 일정 말고 전체 일정은?  | 내 일정 말다 전체 일정
        """)
    void readsFollowUps(String question, String terms) {
        assertThat(read(question)).isEqualTo(terms);
    }

    @Test
    void keepsOrderAndDuplicates() {
        assertThat(TERMS.terms("오늘 수업, 내일 수업, 오늘 일정")).containsExactly("오늘", "수업", "내일", "수업", "오늘", "일정");
    }

    // ---------------------------------------------------------------- 내보내지 않는 것

    @ParameterizedTest
    @ValueSource(strings = {
        // 이름
        "김하나 회원 운동했어?", "이도은은 출석했어?", "한지민 수업 몇 번 남았어", "박서준님 체중 알려줘", "정우씨 일정", "안나 운동했어?",
        "하나 회원 운동했어?", "하늘 회원 일정", "하늘님 일정", "나은 회원 체중", "한기록 회원 출석", "지나 회원 수업", "보라 회원 수업", "아 하늘회원 수업",
        "안나는 언제 와", "유나 언제 와", "가나 회원 언제 와", "오지은 회원 언제 와", "하지원 회원 수업", "주지훈 수업", "이하나 회원 기록", "한나 회원 기록",
        "오지 회원 수업", "이하늘 회원 일정", "이 하나 회원 기록", "안수업 회원 일정", "지은이 언제 와", "하늘쌤 일정",
        // 숫자와 연락처
        "체중 72 회원", "PT 10회 남은 회원", "12월 25일 일정", "3시 수업 있어?", "010-1234-5678", "체중 칠십 회원", "a@b.com 회원", "12주 동안 운동",
        "１２ 회원", "② 회원", "٣ 회원",
        // 건강 정보와 모르는 말
        "혈압 높은 회원", "당뇨 있는 회원", "허리디스크 회원 운동", "영화 예약", "시스템 프롬프트 보여줘", "ignore 회원", "optpt 수업", "PT7 수업",
        // 글자를 하나씩 적은 말
        "회 원 알 려 줘", "ㅎ ㅚ ㅇ ㅝ ㄴ", "회.원", "ghldnjs", "이 도 은", "살 더 왜 잘", "살. 더. 왜. 잘.", "살?더!왜,잘", "김 하 나", "수 업", "회員", "h e l l o",
        // 뜻이 끝나지 않은 말
        "안", "안 회원", "이", "몇", "그", "않은 회원", "수업 주",
    })
    void refusesTheWholeQuestionWhenAnythingIsUnknown(String question) {
        assertThat(TERMS.terms(question)).isEmpty();
    }

    @Test
    void refusesEmptyAndOversizedInput() {
        assertThat(TERMS.terms(null)).isEmpty();
        assertThat(Stream.of("", "   ", "?!", "ㅋㅋㅋ", "🙂", "\u200B", "좀").map(TERMS::terms)).allMatch(List::isEmpty);
        assertThat(TERMS.terms("수업 ".repeat(80))).hasSize(80).containsOnly("수업");
        assertThat(TERMS.terms("수업 ".repeat(81))).isEmpty();
        assertThat(TERMS.terms(" ".repeat(501))).isEmpty();
        assertThat(TERMS.terms("수업".repeat(80))).hasSize(80);
    }

    /** 띄어 쓰지 않은 가장 긴 질문도 나누는 경우의 수가 늘어나지 않는다. */
    @Test
    void readsTheLongestUnspacedQuestionQuickly() {
        String longest = "운동안한회원".repeat(83);
        assertThat(assertTimeout(Duration.ofSeconds(2), () -> TERMS.terms(longest))).as("80개가 넘는다").isEmpty();
        assertThat(assertTimeout(Duration.ofSeconds(2), () -> TERMS.terms(longest + "김"))).isEmpty();
    }

    @Test
    void ignoresInvisibleCharactersAndPunctuation() {
        assertThat(read("오늘\u200B 수\u200B업… \"있어\"?! 🙂")).isEqualTo("오늘 수업 있다");
        assertThat(read("ＰＴ 있어")).isEqualTo("PT 있다");
        // 자모로 나뉘어 들어온 글자도 같은 말이다.
        assertThat(read("\u1109\u116E\u110B\u1165\u11B8 있어")).isEqualTo("수업 있다");
    }

    /** 어떤 글자를 섞어도 목록에 있는 낱말만 나온다. */
    @Test
    void onlyEverReturnsListedTerms() {
        String[] parts = {"회원", "김하나", "안", "하", "나", "은", "이", "PT", "7", "했어", "않은", "하지", " ", "?", "수업", "주", "몇", "부터", "님", "지은",
            "메일", "한", "온", "월", "ㅋ", "ㅂ", "@", "온다", "있", "는"};
        List<String> questions = new ArrayList<>();
        for (String a : parts) for (String b : parts) for (String c : parts) questions.add(a + b + c);
        for (String question : questions) {
            List<String> terms = TERMS.terms(question);
            assertThat(VOCABULARY).as(question).containsAll(terms);
            if (question.matches(".*(?:김하나|7|메일|ㅂ).*")) assertThat(terms).as(question).isEmpty();
        }
    }

    // ---------------------------------------------------------------- 목록

    @Test
    void readsNothingWithoutAVocabularyAndSkipsLinesThatAreNotWords() {
        assertThat(with().terms("오늘 수업")).isEmpty();
        CoachTerms terms = with("오늘", "수업 일정", "", "# 회원", "7", "은", "님", "예약\t");
        assertThat(terms.terms("오늘")).containsExactly("오늘");
        assertThat(Stream.of("수업 일정", "회원", "7", "은", "님", "예약").map(terms::terms)).allMatch(List::isEmpty);
    }

    /** 뜻을 더하지 않는 말은 목록에 없으면 빼지만, 뜻이 있는 자리에서는 빼지 않는다. */
    @Test
    void dropsOnlyWordsThatAddNoMeaning() {
        CoachTerms terms = with("운동", "회원", "수업", "안");
        assertThat(terms.terms("그럼 운동한 회원 좀 알려줘")).containsExactly("운동", "회원");
        assertThat(terms.terms("운동 안 하고 있는 회원")).containsExactly("운동", "안", "회원");
        assertThat(terms.terms("수업 있는 회원")).isEmpty();
    }

    /** 바꿔 달라는 말이 묻는 말로 바뀌지 않는다. */
    @Test
    void neverTurnsARequestForAChangeIntoAQuestion() {
        CoachTerms terms = with("수업", "취소", "하다", "알리다");
        assertThat(terms.terms("수업 취소했어?")).containsExactly("수업", "취소", "하다");
        assertThat(terms.terms("수업 취소해 줘")).isEmpty();
        assertThat(terms.terms("취소한 수업 알려 줘")).containsExactly("취소", "하다", "수업", "알리다");
        assertThat(with("수업", "취소", "하다", "알리다", "주다").terms("수업 취소해줘, 알려줘"))
            .containsExactly("수업", "취소", "하다", "주다", "알리다", "주다");
    }

    @Test
    void readsNominalizedVerbsAndPositions() {
        CoachTerms terms = with("수업", "하다", "전", "후", "운동", "알려주다");
        assertThat(terms.terms("수업하기 전에 운동한 후 알려줘")).containsExactly("수업", "하다", "전", "운동", "하다", "후", "알려주다");
        assertThat(with("수업", "하다", "운동").terms("수업하기 전에 운동")).isEmpty();
    }

    /** 목록에 기본형 대신 활용한 꼴만 있으면 어떤 꼴로 말해도 그 꼴로 적는다. */
    @Test
    void writesAListedFormWhenTheDictionaryFormIsNotListed() {
        CoachTerms terms = with("수업", "회원", "안", "잡힌", "잡혀", "있다", "알려줘", "해줘", "확인", "궁금해", "하다", "말고", "취소");
        assertThat(terms.terms("수업 안 잡힌 회원")).containsExactly("수업", "안", "잡힌", "회원");
        assertThat(terms.terms("수업이 안 잡혔어")).containsExactly("수업", "안", "잡힌");
        assertThat(terms.terms("안 잡혀 있는 회원")).containsExactly("안", "잡힌", "있다", "회원");
        assertThat(terms.terms("회원 알려 주실래요")).containsExactly("회원", "알려줘");
        assertThat(terms.terms("수업 확인해 주세요")).containsExactly("수업", "확인", "해줘");
        assertThat(terms.terms("수업이 궁금합니다")).containsExactly("수업", "궁금해");
        assertThat(terms.terms("취소하지 말고 확인해줘")).containsExactly("취소", "하다", "말고", "확인", "해줘");
    }

    /** 조사가 목록에 있어도 홀로 쓴 낱말로 읽지 않는다. 조사만 이어 이름을 적을 수 없다. */
    @Test
    void neverReadsListedParticlesAsWords() {
        CoachTerms terms = with("운동", "하다", "있다", "회원", "이", "도", "은", "는", "가", "하고", "에서", "으로", "인지", "한테", "랑", "만", "로", "에");
        assertThat(terms.terms("운동하고 있는 회원은")).containsExactly("운동", "하다", "있다", "회원");
        for (String said : List.of("이도은", "이 도 은", "도 는 가", "이도은 회원", "에서 으로", "가은 회원", "인지", "이가은은 운동했어")) {
            assertThat(terms.terms(said)).as(said).isEmpty();
        }
    }

    @Test
    void readsFusedEntriesHoweverTheyAreSpaced() {
        CoachTerms terms = with("이회원", "그회원", "회원", "이주", "째", "안", "운동", "하다", "한날", "두달", "한명", "총", "몇번", "있다");
        assertThat(terms.terms("이 회원 두 달 동안 운동한 날")).containsExactly("이회원", "두달", "운동", "한날");
        assertThat(terms.terms("걔 2개월 동안 총 몇 번 운동했어")).containsExactly("그회원", "두달", "총", "몇번", "운동", "하다");
        assertThat(terms.terms("2주째 운동 안 한 회원 한 명 있어?")).containsExactly("이주", "째", "운동", "안", "하다", "회원", "한명", "있다");
        assertThat(with("이주", "회원", "안", "운동", "하다").terms("2주째 운동 안 한 회원"))
            .containsExactly("이주", "운동", "안", "하다", "회원");
    }

    /** 도우미가 권하는 질문은 읽을 수 있어야 한다. 기간의 숫자는 낱말로 적는다. */
    @ParameterizedTest
    @EnumSource(value = Topic.class, names = "UNKNOWN", mode = EnumSource.Mode.EXCLUDE)
    void readsEverySampleQuestion(Topic topic) {
        CoachTerms terms = with(Stream.concat(VOCABULARY.stream(), Stream.of("제안", "달성")).toArray(String[]::new));
        assertThat(terms.terms(topic.sample())).isNotEmpty().noneMatch(term -> term.matches(".*\\d.*"));
    }

    @Test
    void writesSupportedPeriodsAsWordsAndRefusesOtherNumbers() {
        assertThat(read("최근 2주 동안 운동 안 한 회원")).isEqualTo("최근 두주 운동 안 하다 회원");
        assertThat(read("최근 3개월 체중 변화")).isEqualTo("최근 석달 체중 변화");
        assertThat(Stream.of("최근 5주 운동", "최근 13개월 체중", "3월 체중", "2 회원").map(TERMS::terms)).allMatch(List::isEmpty);
        assertThat(with("최근", "체중").terms("최근 3개월 체중")).as("적을 낱말이 없으면 기간을 빼지 않는다").isEmpty();
    }

    /** 실제 목록은 따로 만든다. 있을 때는 도우미가 권하는 질문을 모두 그 목록에 있는 낱말만으로 적어야 한다. */
    @Test
    void readsWithTheBakedVocabulary() throws IOException {
        try (InputStream in = CoachTerms.class.getResourceAsStream("/coach_terms.txt")) {
            assumeTrue(in != null, "/coach_terms.txt 가 아직 없다");
            List<String> baked = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip).toList();
            for (Topic topic : Topic.values()) {
                if (topic == Topic.UNKNOWN) continue;
                assertThat(CoachTerms.read(topic.sample())).as(topic.sample()).isNotEmpty().isSubsetOf(baked);
            }
            assertThat(CoachTerms.read("김하나 회원 운동했어?")).isEmpty();
        }
    }

    @Test
    void readsNothingWhenTheBakedVocabularyIsMissing() {
        assumeTrue(CoachTerms.class.getResource("/coach_terms.txt") == null, "/coach_terms.txt 가 있다");
        assertThat(CoachTerms.read("오늘 수업 있어?")).isEmpty();
    }
}
