package com.fitcore.api.domain.trainer.inquiry;

import static com.fitcore.api.domain.trainer.inquiry.CoachTerms.Kind.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;

/**
 * 코치의 질문을 정해진 낱말 목록(/coach_terms.txt)의 기본형만으로, 말한 순서대로 다시 적는다. 목록에 없는 글자는 어떤 경우에도
 * 내보내지 않으며, 질문을 저장하거나 기록하지 않는다.
 *
 * <p>질문의 모든 글자가 목록의 낱말이거나 그 낱말에 붙은 조사와 어미여야 한다. 이름, 숫자, 병명처럼 모르는 말이 하나라도 있으면 그 말만
 * 빼지 않고 전체를 비운다. 부정이나 범위("부터")처럼 뜻을 바꾸는 말도 적을 낱말이 목록에 없으면 비운다.
 *
 * <p>주제나 기간을 고르지 않고, 답할 수 있는 질문인지도 보지 않는다. 그것은 CoachQuestionBoundary 와 CoachIntent 가 한다.
 */
@Slf4j
final class CoachTerms {
    private static final int MOST = 80;
    private static final int LONGEST = 500;
    /** 조사나 어미 하나보다 길다. */
    private static final int LONGEST_ENDING = 8;

    /** 앞 조각이 무엇이었는지. 다음에 올 수 있는 말을 정한다. */
    enum Kind {
        START, NOUN, PERSON,
        /** 사람 이름으로도 쓰는 말. 회원을 부르는 말이 뒤에 오면 이름으로 본다. */
        NAMESAKE,
        WEEK, THIS, POINT, MANY, NUMERAL,
        /** 한 글자 낱말. 이어지면 글자를 하나씩 적은 것과 구분할 수 없어 둘까지만 읽는다. WEDGED 는 앞말에 붙여 쓴 것이다. */
        SHORT, SHORT_AGAIN, WEDGED,
        NOT, DENIABLE, ADNOMINAL,
        /** "한", "온"처럼 홀로 쓴 한 글자. 성과 구분할 수 없어 뒤에 붙여 쓴 말은 사람이나 때만 읽는다. */
        LONE,
        LINK, SAID,
        /** "하나", "안나"처럼 이름이나 수일 수 있는 말끝. 문장 끝에서만 읽는다. */
        LAST
    }

    /** 앞에서 본 조각의 종류. LIGHT 와 HELPER 는 목록에 없어도 뜻이 달라지지 않는 "하다"와 보조 용언이다. */
    private enum Lead { NOUN, PERSON, COUNTER, DAY, LOOSE, TIGHT, SHORT, HAIL, NOT, PREDICATE, LIGHT, HELPER, DENIAL }

    /** 어간의 꼴. 꼴마다 붙을 수 있는 어미가 다르다. */
    private enum Tail { BASE, NASAL, EU, N, R, M, B, INFINITIVE, PAST, COPULA }

    /** 조사 앞 글자의 받침. */
    private enum Fit { ANY, CLOSED, OPEN }

    private static final Set<Kind> UNFINISHED = EnumSet.of(POINT, MANY, NUMERAL, NOT, ADNOMINAL, LONE, WEDGED);

    // ---------------------------------------------------------------- 낱말

    private static final Set<String> PEOPLE = Set.of("회원", "고객", "수강생", "사람", "멤버", "코치", "트레이너", "선생", "강사",
        "관장", "회원님", "고객님", "수강생님", "코치님", "트레이너님", "선생님", "강사님", "관장님", "여러분", "쌤", "샘");
    /** 이름으로도 쓰는 낱말과 활용형. 이름을 모두 알 수는 없으므로 나머지는 모르는 말이라서 걸러진다. */
    private static final Set<String> NAMESAKES = Set.of("하나", "하늘", "보라", "나라", "이슬", "사랑", "가을", "여름", "겨울", "봄", "지은",
        "나은", "고은", "보람", "미래", "소리", "다운", "우주", "바다", "나래", "은혜", "지혜", "슬기", "기쁨", "초롱", "아름", "소망", "가람",
        "이주", "미리", "하루", "이상", "현재");
    /** 목록에 있어도 홀로 읽지 않는 글자. 호칭과 한자 숫자다. */
    private static final String NEVER_ALONE = "님씨삼사오육칠구십백천영공";
    private static final String COUNTERS = "주달번회시개건명년월일";
    private static final String THESE = "이번 다음 지난 저번 요번 다다음 지지난 매";
    private static final String POINTERS = "이그저내제네각새첫맨타총";
    private static final String LOOSE_NOUNS = "때날중전후뒤분";
    private static final String NUMERALS = "한두세네석넉";
    private static final String DAYS = "월화수목금토일";

    /** 뜻이 하나인 준말, 입말, 잘못 쓴 말. 앞에서부터 목록에 있는 것으로 적고, 빈칸은 뜻이 없어 빼도 되는 말이다. 띄어쓰기는 없어도 된다. */
    private static final String NOUNS = """
        피티=피티|pt
        pt=pt|피티
        퍼스널 트레이닝=퍼스널트레이닝|피티|pt
        퍼스널=퍼스널|피티|pt
        스케줄=스케줄|일정
        스케쥴=스케줄|일정
        레슨=레슨|수업
        세션=세션|수업
        벤치 프레스=벤치프레스|벤치
        벤치=벤치|벤치프레스
        벤프=벤치프레스|벤치
        벤취=벤치|벤치프레스
        bench=벤치|벤치프레스
        몸무게=몸무게|체중
        체중=체중|몸무게
        프로틴=프로틴|단백질
        단백=단백질
        칼로리=칼로리|열량
        열량=열량|칼로리
        kcal=칼로리|열량
        노쇼=노쇼|불참
        결석=결석|불참
        출석률=출석률|출석 비율
        출석율=출석률|출석 비율
        참석률=참석률|출석률|참석 비율
        참석율=참석률|출석률|참석 비율
        누구=누구|누가
        누가=누구|누가
        누군=누구|누가
        누군지=누구|누가
        누군가요=누구|누가
        누구 누구=누구|누가
        뭐=뭐|무엇
        머=뭐|무엇
        뭘=뭐|무엇
        뭔=뭐|무엇
        뭔지=뭐|무엇
        뭔가요=뭐|무엇
        무엇=무엇|뭐
        언젠지=언제
        언젠가요=언제
        며칠=며칠|몇일
        몇 일=며칠|몇일
        얼마나=얼마나|얼마
        얼만큼=얼마나|얼마
        얼마 만큼=얼마나|얼마
        얼마=얼마|얼마나
        어케=어떻게|어떻다
        어캐=어떻게|어떻다
        어떡해=어떻게|어떻다
        어떻해=어떻게|어떻다
        제일=제일|가장
        가장=가장|제일
        젤=제일|가장
        마니=많이|많다
        많이=많이|많다
        암것도=아무것도
        내일=내일
        낼=내일
        모레=모레
        낼 모레=모레
        요즘=요즘|요새|최근
        요새=요새|요즘|최근
        이거=이것|이거
        이건=이것|이거
        이게=이것|이거
        그거=그것|그거|
        그건=그것|그거|
        그게=그것|그거|
        내가=나|저|내
        제가=저|나|내
        말고=말고|말다
        말구=말고|말다
        없이=없이|없다
        2 주=2주|두주|이주|보름|두 주
        두 주=두주|2주|이주|보름|두 주
        이 주일=이주일|이주|두주|2주|보름|두 주
        보름=보름|2주|두주|이주|두 주
        14 일간=2주|두주|이주|보름|두 주
        14 일 동안=2주|두주|이주|보름|두 주
        최근 14 일=최근 2주|최근 두주|최근 이주|최근 보름|최근 두 주
        3 개월=3개월|삼개월|석달|세달|석 달|세 달
        삼 개월=삼개월|3개월|석달|세달|석 달|세 달
        3 달=석달|세달|3개월|삼개월|석 달|세 달
        석 달=석달|세달|3개월|삼개월|석 달|세 달
        세 달=세달|석달|3개월|삼개월|세 달|석 달
        한 달=한달|한 달
        1 개월=한달|한 달
        1 달=한달|한 달
        두 달=두달|두 달
        2 개월=두달|두 달
        2 달=두달|두 달
        일주일=일주일|한주|한 주
        1 주일=일주일|한주|한 주
        한 주=한주|일주일|한 주
        한 날=한날
        한 명=한명|한 명
        한 번=한번|한 번
        한 번 도=한번도|한번|한 번|
        하나 도=하나도|하나|
        전혀=전혀|
        아예=아예|
        동안=동안|
        그럼=그럼|그러면|
        그러면=그러면|그럼|
        그렇다면=그렇다면|그러면|그럼|
        그리고=그리고|
        근데=근데|그런데|
        그런데=그런데|근데|
        그래서=그래서|
        좀=좀|
        혹시=혹시|
        그냥=그냥|
        걍=그냥|
        일단=일단|
        진짜=진짜|정말|
        정말=정말|진짜|
        안녕하세요=
        부탁 해=부탁|
        부탁 해요=부탁|
        부탁 드려요=부탁|
        부탁 드립니다=부탁|
        부탁 합니다=부탁|
        궁금 해=궁금하다|
        궁금 해요=궁금하다|
        궁금 합니다=궁금하다|
        """;
    private static final String PERSONS = """
        쌤=쌤|선생님|선생|코치
        샘=쌤|선생님|선생|코치
        고객=고객|회원
        수강생=수강생|회원
        사람=사람|회원
        이 회원=이회원|이 회원
        이 사람=이사람|이회원|이 사람|이 회원
        이분=이분|이회원|이 회원
        얘=얘|이회원|이 회원
        그 회원=그회원|그 회원
        그 사람=그사람|그회원|그 사람|그 회원
        그분=그분|그회원|그 회원
        걔=걔|그회원|그 회원
        쟤=쟤|그회원|그 회원
        """;
    private static final String WEEKS = """
        이번 주=이번주|금주|이번 주
        금주=금주|이번주|이번 주
        요번 주=이번주|금주|이번 주
        다음 주=다음주|다음 주
        담 주=다음주|다음 주
        차주=다음주|다음 주
        지난 주=지난주|저번주|지난 주|저번 주
        저번 주=저번주|지난주|저번 주|지난 주
        다다음 주=다다음주|다다음 주
        지지난 주=지지난주|지지난 주
        """;
    private static final String MONTHS = """
        이번 달=이번달|이달|이번 달
        이달=이달|이번달|이번 달
        요번 달=이번달|이달|이번 달
        다음 달=다음달|다음 달
        담 달=다음달|다음 달
        지난 달=지난달|저번달|지난 달|저번 달
        저번 달=저번달|지난달|저번 달|지난 달
        전월=전월|지난달|지난 달
        """;
    /** 꾸미는 말 뒤에서만 읽는 의존 명사. 낱말만으로는 뜻이 없다. */
    private static final String BOUND = "것 거 게 건 걸 건가 건가요 건지 건데";
    private static final Set<String> HAILS = Set.of("아", "어", "음", "네", "넵", "응", "저", "저기", "저기요");
    /** 소리가 같아도 다른 말. 잘못 쓴 "매일"과 "내일"로 읽지 않는다. */
    private static final Pattern OTHER_WORDS = Pattern.compile("메일|네일|결[제재]");

    // ---------------------------------------------------------------- 조사

    private record Suffix(Kind kind, String mark, Fit fit, boolean person) {
    }

    /** 빼면 범위나 비교가 달라지는 조사. 목록에 없으면 읽지 못한 것으로 본다. */
    private static final String MARKS = "부터 까지 보다 마다 밖에 처럼 별 째";
    /** "2주째"의 째는 목록에 없으면 빼도 기간이 그대로다. */
    private static final String SPARE_MARK = "째";
    private static final Map<String, Suffix> SUFFIXES = suffixes();

    private static Map<String, Suffix> suffixes() {
        // 소리가 같은 조사는 먼저 넣은 것으로 읽는다. 순서가 실행할 때마다 달라지지 않게 한다.
        Map<String, Suffix> all = new LinkedHashMap<>();
        Map<Fit, String> plain = new EnumMap<>(Map.of(
            Fit.ANY, "의 도 만 에 에는 에도 에만 엔 에서 에서는 에서도 에서만 에선 에게 에게는 에게도 한테 한테는 한테도 께 께서 께서는"
                + " 만은 만이 만을 만의 쯤 쯤은 쯤에 정도 정도는 씩 간",
            Fit.CLOSED, "은 이 을 과 으로 으로는 으로도 으로만 이랑 이랑은 이나 이라도 이든 이란",
            Fit.OPEN, "는 가 를 와 로 로는 로도 로만 랑 랑은 라도 든 란"));
        plain.forEach((fit, words) -> {
            for (String word : words.split(" ")) {
                all.put(word, new Suffix(null, null, fit, false));
                all.put(word + "요", new Suffix(null, null, fit, false));
                if (fit == Fit.OPEN) continue;
                all.put("들" + word, new Suffix(null, null, Fit.ANY, false));
                all.put("님들" + word, new Suffix(null, null, Fit.ANY, true));
                if (fit == Fit.CLOSED) all.put("님" + word, new Suffix(null, null, Fit.ANY, true));
            }
        });
        for (String word : "요 들".split(" ")) all.put(word, new Suffix(null, null, Fit.ANY, false));
        for (String word : "님 님들 님도 님만 님의 님한테 님에게 님께 하고 님하고 들하고".split(" ")) {
            all.put(word, new Suffix(null, null, Fit.ANY, true));
        }
        for (String mark : MARKS.split(" ")) {
            for (String more : List.of("", "는", "은", "도", "의", "만", "요", "에", "로", "야", "예요", "에요", "죠", "인가요", "인지")) {
                all.put(mark + more, new Suffix(null, mark, Fit.ANY, false));
            }
        }
        // 줄여 쓴 "는"이 붙어도 범위나 비교를 빼지 않는다.
        for (String[] each : new String[][] {{"부턴", "부터"}, {"까진", "까지"}, {"보단", "보다"}}) {
            all.put(each[0], new Suffix(null, each[1], Fit.ANY, false));
        }
        String said = "야 예요 에요 지 지요 죠 니 냐 네 네요 였어 였어요 였지 였죠 였나 였나요 였더라 더라 던가";
        copula(all, SAID, Fit.OPEN, said);
        copula(all, SAID, Fit.ANY, "인가 인가요 인지 인지요 인데요 일까 일까요 입니까 입니다 이야 이에요 이예요 이지 이지요 이죠 이니 이냐 이네"
            + " 이네요 이었어 이었어요 이었지 이었나 이었나요 임 이다 이더라");
        copula(all, LINK, Fit.OPEN, "면 라면 라서 였는데 였는지");
        copula(all, LINK, Fit.ANY, "인데 이고 이면 이라면 이라서 이거나 이며 이었는데 이었는지 일지");
        copula(all, ADNOMINAL, Fit.OPEN, "였던");
        copula(all, ADNOMINAL, Fit.ANY, "인 이었던");
        return all;
    }

    private static void copula(Map<String, Suffix> all, Kind kind, Fit fit, String words) {
        for (String word : words.split(" ")) {
            all.put(word, new Suffix(kind, null, fit, false));
            all.put("님" + word, new Suffix(kind, null, Fit.ANY, true));
        }
    }

    // ---------------------------------------------------------------- 어미

    /** "_" 는 어미가 없는 꼴이다. */
    private static final Map<Tail, Map<String, Kind>> ENDINGS = endings();

    private static Map<Tail, Map<String, Kind>> endings() {
        Map<Tail, Map<String, Kind>> all = new EnumMap<>(Tail.class);
        for (Tail tail : Tail.values()) all.put(tail, new LinkedHashMap<>());
        ending(all, Tail.BASE, DENIABLE, "지 지는 지도 지를 지가 질");
        ending(all, Tail.BASE, LINK, "고 고서 고는 고도 구 거나 게 게끔 도록 자마자 지만 다가 길래 더니 던데 다고 다면");
        ending(all, Tail.BASE, NOUN, "기 기는 긴 기가 기도 기를");
        ending(all, Tail.BASE, ADNOMINAL, "던 다는");
        ending(all, Tail.BASE, SAID, "지요 죠 다 더라 더라고 더라고요 던데요 던가 던가요 던지 대 대요 잖아 잖아요 거든 거든요 자 구나 군 군요"
            + " 고요 구요");
        ending(all, Tail.NASAL, ADNOMINAL, "는");
        ending(all, Tail.NASAL, LINK, "는데 는데도 느라 느라고 는지 는지도 는다고 는다면");
        ending(all, Tail.NASAL, SAID, "나 나요 니 냐 냐고 네 네요 는데요 는가 는가요 는지요 는다 는군 는군요 는구나 는대 는대요 습니다 습니까");
        ending(all, Tail.EU, LINK, "면 면서 니까 니 려면 려고 러 며 므로 라고 라면");
        ending(all, Tail.EU, ADNOMINAL, "려는");
        ending(all, Tail.EU, SAID, "려나 려나요 려고요 라");
        ending(all, Tail.N, ADNOMINAL, "_ 다는");
        ending(all, Tail.N, LINK, "데 데도 지 지도 다고 다면");
        ending(all, Tail.N, SAID, "데요 지요 가 가요 다 대 대요 걸 걸요");
        ending(all, Tail.R, ADNOMINAL, "_");
        ending(all, Tail.R, LINK, "지 지도 수록 려고 려면");
        ending(all, Tail.R, SAID, "까 까요 게 게요 께 께요 래 래요 걸 걸요");
        ending(all, Tail.M, SAID, "_");
        ending(all, Tail.B, SAID, "니다 니까 시오 쇼");
        ending(all, Tail.INFINITIVE, SAID, "_ 요 용 서요 야지 야지요 야죠 라");
        ending(all, Tail.INFINITIVE, LINK, "서 서는 서도 도 야 야만 다가");
        ending(all, Tail.PAST, SAID, "어 어요 어용 다 나 나요 니 냐 네 네요 지 지요 죠 는데요 는지요 을까 을까요 습니다 습니까 음 더라 더라고 더라고요"
            + " 대 대요 거든 거든요 잖아 잖아요 구나 군 군요 는가 는가요 던가 던가요 던데요 으려나 으려나요 고요 구요");
        ending(all, Tail.PAST, LINK, "고 는데 는데도 는지 는지도 지만 으면 으니까 으니 다가 거나 더니 던데 던지 길래 다고 다면 을지");
        ending(all, Tail.PAST, ADNOMINAL, "던 다는 을");
        ending(all, Tail.COPULA, SAID, "야 에요 예요 었어 었어요 었지 었나 었나요");
        ending(all, Tail.COPULA, LINK, "라 라서 라고 었는데");
        return all;
    }

    private static void ending(Map<Tail, Map<String, Kind>> all, Tail tail, Kind kind, String words) {
        for (String word : words.split(" ")) all.get(tail).put(word.equals("_") ? "" : word, kind);
    }

    // ---------------------------------------------------------------- 용언

    private static final List<String> LIGHT_VERBS = List.of("하다", "되다");
    /** "주다"는 넣지 않는다. 빼면 "취소해 줘"가 "취소했어"와 같아진다. */
    private static final List<String> HELPER_VERBS = List.of("있다", "보다", "싶다", "놓다", "두다");
    /** 답을 달라는 말. 목록에 없으면 값으로 적고, 값도 없으면 뺀다. */
    private static final Map<String, String> REQUESTS = new TreeMap<>(Map.of("알려주다", "알리다", "보여주다", "보이다", "말해주다", "말하다",
        "가르쳐주다", "가르치다", "찾아주다", "찾다", "골라주다", "고르다", "뽑아주다", "뽑다", "봐주다", "보다"));
    /** 목록에 기본형 없이 "잡힌", "궁금해"처럼 활용한 꼴만 있을 수 있는 용언. 그때는 어떤 꼴로 말해도 목록에 있는 꼴로 적는다. */
    private static final List<String> LISTED_BY_FORM = List.of("잡히다", "비다", "멈추다", "궁금하다", "어떻다", "해주다");
    /** 부정을 적을 낱말이 한쪽만 있을 때 바꿔 적을 말. */
    private static final Map<String, String> DENIALS = new TreeMap<>(Map.of("않다", "안", "못하다", "못"));

    /** 활용이 불규칙한 어간. 어떤 말이 불규칙한지는 규칙으로 알 수 없다. */
    private static final Pattern REGULAR_B = Pattern.compile(".*[잡입뽑씹집접꼽좁업굽]");
    private static final Pattern IRREGULAR_D = Pattern.compile(".*(?:듣|묻|걷|싣|깨닫)");
    private static final Pattern IRREGULAR_S = Pattern.compile(".*[낫짓붓잇긋젓]");
    private static final Pattern IRREGULAR_H = Pattern.compile("(?:어떻|그렇|이렇|저렇)");
    private static final Pattern REGULAR_REU = Pattern.compile(".*[따치들]르");

    private static final char FIRST = '가';
    private static final int VOWELS = 21;
    private static final int FINALS = 28;
    private static final int A = 0, AE = 1, YAE = 3, EO = 4, E = 5, YEO = 6, YE = 7, O = 8, WA = 9, WAE = 10, OE = 11, U = 13, WO = 14,
        WE = 15, EU = 18, I = 20;
    private static final int N_FINAL = 4, NH = 6, L = 8, LM = 10, LH = 15, M = 16, B = 17, BS = 18, S = 19, SS = 20;

    private static boolean hangul(char letter) {
        return letter >= FIRST && letter <= '힣';
    }

    private static int vowel(char letter) {
        return (letter - FIRST) / FINALS % VOWELS;
    }

    private static int last(char letter) {
        return (letter - FIRST) % FINALS;
    }

    /** 끝 글자의 모음과 받침을 바꾼 것. */
    private static String shaped(String word, int vowel, int last) {
        char letter = word.charAt(word.length() - 1);
        int initial = (letter - FIRST) / (VOWELS * FINALS);
        return word.substring(0, word.length() - 1) + (char) (FIRST + (initial * VOWELS + vowel) * FINALS + last);
    }

    private static String closed(String word, int last) {
        return shaped(word, vowel(word.charAt(word.length() - 1)), last);
    }

    private static boolean bright(char letter) {
        return vowel(letter) == A || vowel(letter) == O;
    }

    /** "아/어"가 붙은 꼴. 준 것과 줄지 않은 것을 모두 돌려준다. */
    private static List<String> infinitives(String stem) {
        char end = stem.charAt(stem.length() - 1);
        String open = closed(stem, 0);
        String harmony = bright(end) ? "아" : "어";
        if (last(end) != 0) {
            if (last(end) == B && !REGULAR_B.matcher(stem).matches()) {
                return List.of(open + (stem.equals("돕") || stem.equals("곱") ? "와" : "워"));
            }
            if (IRREGULAR_D.matcher(stem).matches()) return List.of(closed(stem, L) + harmony);
            if (IRREGULAR_S.matcher(stem).matches()) return List.of(open + harmony);
            if (IRREGULAR_H.matcher(stem).matches()) return List.of(shaped(stem, AE, 0));
            return List.of(stem + harmony);
        }
        if (end == '하') return List.of(shaped(stem, AE, 0), stem + "여");
        return switch (vowel(end)) {
            case A, EO, YEO -> List.of(stem);
            case O -> List.of(shaped(stem, WA, 0), stem + "아");
            case U -> List.of(shaped(stem, WO, 0), stem + "어");
            case I -> List.of(shaped(stem, YEO, 0), stem + "어");
            case OE -> List.of(shaped(stem, WAE, 0), stem + "어");
            case EU -> {
                if (stem.length() == 1) yield List.of(shaped(stem, EO, 0));
                String before = stem.substring(0, stem.length() - 1);
                boolean light = bright(before.charAt(before.length() - 1));
                yield end == '르' && !REGULAR_REU.matcher(stem).matches()
                    ? List.of(closed(before, L) + (light ? "라" : "러")) : List.of(shaped(stem, light ? A : EO, 0));
            }
            case AE, E -> List.of(stem, stem + "어");
            default -> List.of(stem + "어");
        };
    }

    /** 어간의 모든 꼴. 높임의 "시"가 붙은 어간까지 만든다. */
    private static Map<String, Set<Tail>> shapes(String stem) {
        Map<String, Set<Tail>> shapes = new LinkedHashMap<>();
        shapes(shapes, stem);
        String honored = shapes.entrySet().stream().filter(shape -> shape.getValue().contains(Tail.EU)).map(Map.Entry::getKey)
            .findFirst().orElseThrow();
        if (last(honored.charAt(honored.length() - 1)) == L) honored = closed(honored, 0);
        shapes(shapes, honored + "시");
        // "하세요"의 세는 셔가 바뀐 것이다.
        shape(shapes, honored + "세", Tail.INFINITIVE);
        return shapes;
    }

    private static void shapes(Map<String, Set<Tail>> shapes, String stem) {
        int last = last(stem.charAt(stem.length() - 1));
        String soft = stem;
        if (last == B && !REGULAR_B.matcher(stem).matches()) soft = closed(stem, 0) + "우";
        else if (IRREGULAR_D.matcher(stem).matches()) soft = closed(stem, L) + "으";
        else if (IRREGULAR_S.matcher(stem).matches()) soft = closed(stem, 0) + "으";
        else if (IRREGULAR_H.matcher(stem).matches()) soft = closed(stem, 0);
        else if (last != 0 && last != L) soft = stem + "으";

        shape(shapes, stem, Tail.BASE);
        shape(shapes, last == L ? closed(stem, 0) : stem, Tail.NASAL);
        shape(shapes, soft, Tail.EU);
        shape(shapes, closed(soft, N_FINAL), Tail.N);
        shape(shapes, closed(soft, L), Tail.R);
        shape(shapes, closed(soft, last == L ? LM : M), Tail.M);
        shape(shapes, closed(soft, B), Tail.B);
        shape(shapes, stem + "겠", Tail.PAST);
        for (String infinitive : infinitives(stem)) {
            shape(shapes, infinitive, Tail.INFINITIVE);
            shape(shapes, closed(infinitive, SS), Tail.PAST);
            shape(shapes, closed(infinitive, SS) + "었", Tail.PAST);
        }
    }

    private static void shape(Map<String, Set<Tail>> shapes, String surface, Tail tail) {
        shapes.computeIfAbsent(surface, key -> EnumSet.noneOf(Tail.class)).add(tail);
    }

    // ---------------------------------------------------------------- 질문의 글자

    /** 글자만 이어 붙인 것. gaps 는 그 글자 앞을 띄어 썼는지, stops 는 문장부호가 있었는지다. */
    private record Text(String letters, boolean[] gaps, boolean[] stops) {
        /** 읽을 수 없는 글자나 범위를 뜻하는 기호가 있으면 null. */
        static Text of(String raw) {
            // 웃음과 울음은 뜻이 없다. NFKC 가 첫가끝 자모로 바꾸기 전에 지운다.
            String text = Normalizer.normalize(raw.replaceAll("[ㅋㅎㅠㅜ]+", " "), Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("\\p{Cf}+", "").replace("%", "퍼센트");
            if (RANGE.matcher(text).find()) return null;
            StringBuilder letters = new StringBuilder();
            boolean[] gaps = new boolean[text.length() + 1];
            boolean[] stops = new boolean[text.length() + 1];
            gaps[0] = true;
            for (int i = 0; i < text.length(); i++) {
                char each = text.charAt(i);
                if (hangul(each) || each >= 'a' && each <= 'z' || each >= '0' && each <= '9') {
                    letters.append(each);
                } else if (Character.isLetterOrDigit(text.codePointAt(i))) {
                    return null;
                } else {
                    gaps[letters.length()] = true;
                    stops[letters.length()] |= ".,!?;:\n".indexOf(each) >= 0;
                }
            }
            return letters.isEmpty() ? null : new Text(letters.toString(), gaps, stops);
        }

        boolean joined(int from, int to, long allowed) {
            for (int at = from; at < to; at++) {
                if (gaps[at] && (stops[at] || (allowed >> at - from & 1) == 0)) return false;
            }
            return true;
        }
    }

    private static final Pattern RANGE = Pattern.compile("(?<=[\\p{L}\\p{N}])[~\\-\u2013\u2014](?=[\\p{L}\\p{N}])");

    /** 소리가 같은 글자를 하나로 모은 것. "햇어"와 "했어", "됬어"와 "됐어", "않 한"과 "안 한"을 같은 말로 본다. */
    private static String sound(String text) {
        StringBuilder same = new StringBuilder();
        for (char each : text.toCharArray()) {
            if (!hangul(each)) {
                same.append(each);
                continue;
            }
            int vowel = switch (vowel(each)) {
                case AE -> E;
                case YAE -> YE;
                case WAE, WE -> OE;
                default -> vowel(each);
            };
            int last = switch (last(each)) {
                case SS -> S;
                case NH -> N_FINAL;
                case BS -> B;
                case LH -> L;
                default -> last(each);
            };
            same.append(shaped(String.valueOf(each), vowel, last));
        }
        return same.toString();
    }

    // ---------------------------------------------------------------- 나누기

    /** late 는 다음 말 뒤에, early 는 앞말 앞에 적을 부정이다. single 은 한 글자 용언이다. */
    private record Piece(int end, Lead lead, Kind kind, List<String> terms, String late, String early, boolean single) {
    }

    private record Word(String spelled, Lead lead, Kind kind, List<String> terms, String late, long gaps) {
    }

    private record Stem(Lead lead, Tail tail, List<String> terms, String early, long gaps) {
    }

    /** 앞 조각 뒤에 이 조각이 올 수 있는지. */
    private static boolean follows(Kind before, Lead next, boolean glued, boolean stop) {
        if (stop) return !UNFINISHED.contains(before) && follows(START, next, false, false);
        boolean placed = switch (next) {
            case COUNTER -> before == THIS || before == MANY || before == NUMERAL || before == POINT;
            case DAY -> before == WEEK;
            case TIGHT -> before == ADNOMINAL || before == LONE;
            case LOOSE -> EnumSet.of(ADNOMINAL, LONE, NOUN, PERSON, WEEK, POINT, THIS, MANY).contains(before);
            case DENIAL -> before == DENIABLE;
            case LIGHT -> EnumSet.of(NOUN, SHORT, SHORT_AGAIN, WEDGED, NOT, LINK).contains(before);
            case HELPER -> before == LINK || before == SAID;
            case HAIL -> before == START;
            case PERSON -> before != SAID && before != NAMESAKE;
            default -> true;
        };
        boolean predicate = next == Lead.PREDICATE || next == Lead.LIGHT;
        return placed && switch (before) {
            case NOT -> predicate;
            case WEDGED -> predicate || next == Lead.NOT;
            case SHORT, SHORT_AGAIN -> !glued || predicate || next == Lead.NOT;
            case NUMERAL -> next == Lead.COUNTER;
            case MANY -> next == Lead.COUNTER || next == Lead.NOUN || next == Lead.LOOSE;
            case POINT -> next == Lead.COUNTER || next == Lead.NOUN || next == Lead.LOOSE || next == Lead.PERSON
                || next == Lead.SHORT && !glued;
            case DENIABLE -> next == Lead.DENIAL;
            case LAST -> next == Lead.NOT;
            case LONE -> next == Lead.PERSON || next == Lead.TIGHT || next == Lead.LOOSE || !glued && next == Lead.NOUN;
            default -> true;
        };
    }

    /** 앞말에 따라 달라지는 종류. 올 수 없는 자리면 null. 한 글자 낱말은 문장부호를 사이에 두어도 이어진 것으로 센다. */
    private static Kind settled(Kind before, Piece piece, boolean glued) {
        if (piece.kind() == SHORT) {
            if (glued) return WEDGED;
            return before == SHORT_AGAIN ? null : before == SHORT ? SHORT_AGAIN : SHORT;
        }
        return piece.single() && piece.kind() == ADNOMINAL && !glued && before != NOT ? LONE : piece.kind();
    }

    /** 목록으로 만든 사전. bySound 면 소리가 같은 말까지 찾는다. */
    private final class Lexicon {
        private final boolean bySound;
        private final Map<String, Word> words = new HashMap<>();
        private final Map<String, List<Stem>> stems = new HashMap<>();
        private final Map<String, Suffix> suffixes = new HashMap<>();
        private final Map<Tail, Map<String, Kind>> endings = new EnumMap<>(Tail.class);
        private int longest;

        Lexicon(boolean bySound) {
            this.bySound = bySound;
            SUFFIXES.forEach((word, suffix) -> suffixes.putIfAbsent(key(word), suffix));
            ENDINGS.forEach((tail, all) -> {
                endings.put(tail, new HashMap<>());
                all.forEach((word, kind) -> endings.get(tail).putIfAbsent(key(word), kind));
            });
            baked.values().forEach(this::learn);
            phrases(NOUNS, Lead.NOUN, NOUN);
            phrases(MONTHS, Lead.NOUN, NOUN);
            phrases(WEEKS, Lead.NOUN, WEEK);
            phrases(PERSONS, Lead.PERSON, PERSON);
            for (String word : BOUND.split(" ")) phrase(word, "것|", Lead.TIGHT, NOUN);
            phrase("수", "수|", Lead.TIGHT, NOUN);
            phrase("적", "적|", Lead.TIGHT, NOUN);
            phrase("지", "", Lead.TIGHT, NOUN);
            phrase("중", "중|", Lead.LOOSE, NOUN);
            phrase("정도", "정도|", Lead.LOOSE, NOUN);
            phrase("분", "분|사람|회원", Lead.LOOSE, PERSON);
            for (char day : DAYS.toCharArray()) {
                for (String said : List.of("욜", "욜날", "요일날")) phrase(day + said, day + "요일", Lead.NOUN, NOUN);
            }
            for (char unit : COUNTERS.toCharArray()) {
                String counted = "몇" + unit + "|몇 " + unit;
                phrase("몇 " + unit, counted, Lead.NOUN, NOUN);
                // "나"는 "미나", "세나"처럼 이름의 끝일 수 있어 세는 말 뒤에서만 조사로 읽는다.
                if (last(unit) == 0) phrase("몇 " + unit + "나", counted + (unit == '개' ? "|몇" : ""), Lead.NOUN, NOUN);
            }
            deny("안", "않다");
            deny("못", "못하다");
            LIGHT_VERBS.forEach(verb -> support(verb, Lead.LIGHT));
            HELPER_VERBS.forEach(verb -> support(verb, Lead.HELPER));
            REQUESTS.forEach((verb, plain) -> {
                boolean listed = baked.containsKey(plain);
                if (baked.containsKey(verb) || listed && baked.containsKey("주다")) return;
                String form = listedForm(verb);
                conjugate(verb, Lead.PREDICATE, form != null ? List.of(form) : listed ? List.of(plain) : List.of(), null);
            });
            for (String verb : LISTED_BY_FORM) {
                String form = baked.containsKey(verb) ? null : listedForm(verb);
                if (form != null) conjugate(verb, Lead.PREDICATE, List.of(form), null);
            }
            DENIALS.forEach((verb, before) -> {
                if (baked.containsKey(verb)) conjugate(verb, Lead.DENIAL, List.of(verb), null);
                else if (baked.containsKey(before)) conjugate(verb, Lead.DENIAL, List.of(), baked.get(before));
            });
            String stop = baked.containsKey("말다") ? "말다" : listedForm("말다");
            if (stop != null) conjugate("말다", Lead.DENIAL, List.of(stop), null);
        }

        /** 이 용언을 활용한 꼴 가운데 목록에 있는 첫 낱말. 없으면 null. */
        private String listedForm(String verb) {
            Map<String, Set<Tail>> shapes = shapes(verb.substring(0, verb.length() - 1));
            return baked.keySet().stream().filter(word -> shapes.entrySet().stream().anyMatch(shape -> word.startsWith(shape.getKey())
                && shape.getValue().stream().anyMatch(tail -> ENDINGS.get(tail).containsKey(word.substring(shape.getKey().length())))))
                .findFirst().map(baked::get).orElse(null);
        }

        private String key(String word) {
            return bySound ? sound(word) : word;
        }

        private void learn(String term) {
            String word = term.toLowerCase(Locale.ROOT);
            boolean predicate = word.length() > 1 && word.endsWith("다") && word.chars().allMatch(each -> hangul((char) each));
            // 이다와 마다는 조사이고, 않다와 말다는 "-지" 뒤에서만 읽는다. 나다는 "안나"라는 이름과 구분할 수 없다.
            if (predicate && !Set.of("이다", "마다", "않다", "말다", "나다").contains(word)) {
                conjugate(word, Lead.PREDICATE, List.of(term), null);
            }
            // 조사는 목록에 있어도 앞말에 붙은 것만 읽는다. "이 회원"의 이는 조사가 아니다.
            boolean particle = SUFFIXES.containsKey(word) && !POINTERS.contains(word);
            if (predicate || particle || word.length() == 1 && NEVER_ALONE.contains(word)) return;
            Lead lead = Lead.NOUN;
            Kind kind = NOUN;
            if (PEOPLE.contains(word)) {
                lead = Lead.PERSON;
                kind = PERSON;
            } else if (NAMESAKES.contains(word)) {
                kind = NAMESAKE;
            } else if (Arrays.asList(THESE.split(" ")).contains(word)) {
                kind = THIS;
            } else if (word.length() == 1) {
                if (word.equals("안") || word.equals("못")) return;
                if (word.equals("몇")) kind = MANY;
                else if (NUMERALS.contains(word) && !word.equals("네")) kind = NUMERAL;
                else if (POINTERS.contains(word)) kind = POINT;
                else if (COUNTERS.contains(word)) {
                    lead = Lead.COUNTER;
                    kind = word.equals("주") ? WEEK : NOUN;
                } else if (LOOSE_NOUNS.contains(word)) lead = Lead.LOOSE;
                else {
                    lead = Lead.SHORT;
                    kind = SHORT;
                }
            }
            add(new Word(word, lead, kind, List.of(term), null, within(word.length())));
        }

        /** 두 글자가 넘는 말끼리 이어진 낱말은 그 사이를 띄어 써도 같은 말이다. */
        private long within(int length) {
            long gaps = 0;
            for (int at = 2; at <= length - 2; at++) gaps |= 1L << at;
            return gaps;
        }

        private void add(Word word) {
            longest = Math.max(longest, word.spelled().length());
            // 소리가 같은 다른 낱말이 있으면 어느 쪽인지 알 수 없다. 앞서 넣은 것이 목록의 낱말이다.
            words.merge(key(word.spelled()), word, (old, now) -> old.spelled().equals(now.spelled()) || now.terms().equals(old.terms())
                ? old : new Word(old.spelled(), old.lead(), old.kind(), null, null, old.gaps()));
        }

        private void phrases(String lines, Lead lead, Kind kind) {
            lines.lines().forEach(line -> {
                String[] parts = line.split("=", 2);
                phrase(parts[0], parts[1], lead, kind);
            });
        }

        private void phrase(String said, String choices, Lead lead, Kind kind) {
            long gaps = 0;
            StringBuilder word = new StringBuilder();
            for (char each : said.toCharArray()) {
                if (each == ' ') gaps |= 1L << word.length();
                else word.append(each);
            }
            for (String choice : choices.split("\\|", -1)) {
                List<String> terms = choice.isEmpty() ? List.of() : Arrays.asList(choice.split(" "));
                if (!baked.keySet().containsAll(terms)) continue;
                Word phrase = new Word(word.toString(), lead, kind, terms.stream().map(baked::get).toList(), null, gaps);
                Word own = words.get(key(phrase.spelled()));
                // 띄어 쓸 수 있는 자리는 목록의 낱말에도 옮긴다.
                if (own != null && own.spelled().equals(phrase.spelled()) && own.terms() != null) {
                    words.put(key(own.spelled()), new Word(own.spelled(), lead, own.kind() == NAMESAKE ? NAMESAKE : kind,
                        own.terms(), null, own.gaps() | gaps));
                } else {
                    add(phrase);
                }
                return;
            }
        }

        private void deny(String word, String after) {
            if (baked.containsKey(word)) add(new Word(word, Lead.NOT, NOT, List.of(word), null, 0));
            else if (baked.containsKey(after)) add(new Word(word, Lead.NOT, NOT, List.of(), after, 0));
        }

        private void support(String verb, Lead lead) {
            if (!baked.containsKey(verb)) conjugate(verb, lead, List.of(), null);
        }

        private void conjugate(String verb, Lead lead, List<String> terms, String early) {
            String stem = verb.substring(0, verb.length() - 1);
            int end = stem.length() - 1;
            // "알려 주다", "예약 하다"처럼 뒤에 붙은 용언은 띄어 쓰기도 한다.
            long gaps = within(stem.length()) | (end > 0 && "주보하되".indexOf(stem.charAt(end)) >= 0 ? 1L << end : 0);
            Map<String, Set<Tail>> shapes = shapes(stem);
            if (verb.equals("말다")) {
                shape(shapes, "마", Tail.INFINITIVE);
                shape(shapes, "마세", Tail.INFINITIVE);
            }
            if (verb.equals("아니다")) shape(shapes, "아니", Tail.COPULA);
            shapes.forEach((surface, tails) -> {
                longest = Math.max(longest, surface.length());
                List<Stem> same = stems.computeIfAbsent(key(surface), key -> new ArrayList<>());
                tails.forEach(tail -> same.add(new Stem(lead, tail, terms, early, gaps)));
            });
        }

        /** 처음부터 끝까지 나눈 조각. 조각이 가장 적은 것을 고르고, 나눌 수 없으면 null. */
        private List<Piece> split(Text text) {
            String letters = key(text.letters());
            int size = letters.length();
            Kind[] kinds = Kind.values();
            int[][] costs = new int[size + 1][kinds.length];
            Piece[][] chosen = new Piece[size][kinds.length];
            for (Kind kind : kinds) costs[size][kind.ordinal()] = UNFINISHED.contains(kind) ? Integer.MAX_VALUE : 0;
            for (int at = size - 1; at >= 0; at--) {
                Arrays.fill(costs[at], Integer.MAX_VALUE);
                List<Piece> pieces = pieces(text, letters, at);
                for (Kind before : kinds) {
                    for (Piece piece : pieces) {
                        boolean glued = !text.gaps()[at];
                        if (!follows(before, piece.lead(), glued, text.stops()[at])) continue;
                        Kind kind = settled(before, piece, glued);
                        if (kind == null || costs[piece.end()][kind.ordinal()] == Integer.MAX_VALUE) continue;
                        // 낱말을 빼는 것보다 적는 쪽을 고른다.
                        int cost = costs[piece.end()][kind.ordinal()] + (piece.terms().isEmpty() ? 15 : 10);
                        if (cost >= costs[at][before.ordinal()]) continue;
                        costs[at][before.ordinal()] = cost;
                        chosen[at][before.ordinal()] = piece;
                    }
                }
            }
            if (costs[0][START.ordinal()] == Integer.MAX_VALUE) return null;
            List<Piece> pieces = new ArrayList<>();
            Kind before = START;
            for (int at = 0; at < size;) {
                Piece piece = chosen[at][before.ordinal()];
                pieces.add(piece);
                before = settled(before, piece, !text.gaps()[at]);
                at = piece.end();
            }
            return pieces;
        }

        /** 이 자리에서 시작할 수 있는 조각. 긴 것부터 보고, 길이가 같으면 활용한 꼴보다 목록에 그대로 있는 낱말을 먼저 본다. */
        private List<Piece> pieces(Text text, String letters, int from) {
            List<Piece> pieces = new ArrayList<>();
            List<Piece> conjugated = new ArrayList<>();
            for (int to = Math.min(letters.length(), from + longest); to > from; to--) {
                String surface = letters.substring(from, to);
                Word word = words.get(surface);
                if (word != null && word.terms() != null && spelled(text, from, word)
                    && text.joined(from + 1, to, word.gaps() >> 1)) {
                    pieces.add(new Piece(to, word.lead(), word.kind(), word.terms(), word.late(), null, false));
                    if (word.lead() != Lead.NOT) suffixed(pieces, text, letters, to, word.lead(), word.kind(), word.terms());
                }
                for (Stem stem : stems.getOrDefault(surface, List.of())) {
                    if (text.joined(from + 1, to, stem.gaps() >> 1)) predicates(conjugated, text, letters, from, to, stem);
                }
                if (HAILS.contains(surface) && text.joined(from + 1, to, 0) && (to == letters.length() || text.gaps()[to])) {
                    pieces.add(new Piece(to, Lead.HAIL, NAMESAKE, List.of(), null, null, false));
                }
            }
            days(pieces, text, letters, from);
            pieces.addAll(conjugated);
            pieces.sort(Comparator.comparingInt(Piece::end).reversed());
            return pieces;
        }

        /** 한 글자 낱말은 소리만 같은 것을 받지 않는다. 부정은 "않 한"처럼 흔히 잘못 쓰고 뒤에 용언이 와야 하므로 받는다. */
        private boolean spelled(Text text, int from, Word word) {
            return !bySound || word.spelled().length() > 1 || text.letters().startsWith(word.spelled(), from)
                || word.lead() == Lead.NOT && text.letters().startsWith("않", from);
        }

        private void suffixed(List<Piece> pieces, Text text, String letters, int from, Lead lead, Kind kind, List<String> terms) {
            int end = Math.min(letters.length(), from + LONGEST_ENDING);
            for (int to = from + 1; to <= end && !text.gaps()[to - 1]; to++) {
                Suffix suffix = suffixes.get(letters.substring(from, to));
                if (suffix == null || suffix.person() && lead != Lead.PERSON && kind != PERSON || !fits(text, from, suffix)
                    || suffix.mark() != null && !baked.containsKey(suffix.mark()) && !suffix.mark().equals(SPARE_MARK)) continue;
                List<String> all = new ArrayList<>(terms);
                if (suffix.mark() != null && baked.containsKey(suffix.mark())) all.add(baked.get(suffix.mark()));
                // 조사가 붙은 말은 더는 다음 말을 꾸미지 않는다. "이번 주에"의 주도 요일을 거느리지 않는다.
                Kind now = suffix.kind() != null ? suffix.kind() : kind == PERSON || kind == NAMESAKE || kind == SHORT ? kind : NOUN;
                if (kind == POINT || kind == NUMERAL) continue;
                pieces.add(new Piece(to, lead, now, List.copyOf(all), null, null, false));
            }
        }

        private boolean fits(Text text, int from, Suffix suffix) {
            char before = text.letters().charAt(from - 1);
            // "회원는"은 흔한 잘못이지만, 받침 없는 말 뒤의 은은 "이주은", "최고은"처럼 이름의 끝 글자다.
            if (bySound && hangul(before) && last(before) == 0 && text.letters().startsWith("은", from)) return false;
            if (bySound || suffix.fit() == Fit.ANY || !hangul(before)) return true;
            boolean open = last(before) == 0 || last(before) == L && text.letters().startsWith("로", from);
            return open == (suffix.fit() == Fit.OPEN);
        }

        private void predicates(List<Piece> pieces, Text text, String letters, int from, int middle, Stem stem) {
            Map<String, Kind> known = endings.get(stem.tail());
            int end = Math.min(letters.length(), middle + LONGEST_ENDING);
            for (int to = middle; to <= end && (to == middle || !text.gaps()[to - 1]); to++) {
                Kind kind = known.get(letters.substring(middle, to));
                String surface = text.letters().substring(from, to);
                // "지은 회원", "나은 회원"은 사람을 부른 말일 수 있다.
                if (kind == null || kind == ADNOMINAL && NAMESAKES.contains(surface)) continue;
                if (surface.endsWith("나") && surface.length() <= 2 && last(surface.charAt(0)) == 0) kind = LAST;
                pieces.add(new Piece(to, stem.lead(), kind, stem.terms(), null, stem.early(), surface.length() == 1));
            }
        }

        /** "다음 주 월수금"처럼 주를 말한 뒤에 줄여 쓴 요일. */
        private void days(List<Piece> pieces, Text text, String letters, int from) {
            List<String> terms = new ArrayList<>();
            for (int to = from; to < letters.length() && DAYS.indexOf(letters.charAt(to)) >= 0 && (to == from || !text.gaps()[to]);) {
                String day = baked.get(letters.charAt(to) + "요일");
                if (day == null || terms.contains(day)) return;
                terms.add(day);
                to++;
                List<Piece> read = new ArrayList<>(List.of(new Piece(to, Lead.DAY, NOUN, List.copyOf(terms), null, null, false)));
                suffixed(read, text, letters, to, Lead.DAY, NOUN, terms);
                read.stream().filter(piece -> piece.end() == letters.length() || text.gaps()[piece.end()]).forEach(pieces::add);
            }
        }
    }

    // ---------------------------------------------------------------- 읽기

    /** 소문자로 바꾼 낱말과 목록에 적힌 그대로의 낱말. */
    private final Map<String, String> baked = new LinkedHashMap<>();
    private final Lexicon exact;
    private final Lexicon alike;

    private static final Pattern TERM = Pattern.compile("(?=.*[가-힣a-zA-Z])[가-힣a-zA-Z0-9]{1,20}");

    /** 낱말이 아닌 줄은 쓰지 않는다. */
    CoachTerms(Collection<String> vocabulary) {
        for (String term : vocabulary) {
            if (TERM.matcher(term).matches()) baked.putIfAbsent(term.toLowerCase(Locale.ROOT), term);
        }
        exact = new Lexicon(false);
        alike = new Lexicon(true);
    }

    /** 말한 순서의 기본형 1~80개. 안전하게 읽지 못했으면 비어 있다. */
    static List<String> read(String raw) {
        return Baked.TERMS.terms(raw);
    }

    List<String> terms(String raw) {
        if (raw == null || raw.length() > LONGEST) return List.of();
        Text text = Text.of(raw);
        if (text == null) return List.of();
        List<Piece> pieces = exact.split(text);
        if (pieces == null && !OTHER_WORDS.matcher(text.letters()).find()) pieces = alike.split(text);
        List<String> terms = pieces == null ? List.of() : terms(pieces);
        return terms.size() > MOST ? List.of() : List.copyOf(terms);
    }

    private List<String> terms(List<Piece> pieces) {
        List<String> terms = new ArrayList<>();
        int previous = 0;
        String late = null;
        for (Piece piece : pieces) {
            if (piece.early() != null) terms.add(previous, piece.early());
            previous = terms.size();
            terms.addAll(piece.terms());
            if (late != null) terms.add(late);
            late = piece.late() == null ? null : baked.get(piece.late());
        }
        return terms;
    }

    /** 처음 읽을 때 한 번만 만든다. */
    private static final class Baked {
        private static final CoachTerms TERMS = new CoachTerms(vocabulary());

        /** 목록이 없으면 아무것도 내보내지 않는다. */
        private static List<String> vocabulary() {
            try (InputStream in = CoachTerms.class.getResourceAsStream("/coach_terms.txt")) {
                if (in != null) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\uFEFF", "").lines().map(String::strip).toList();
                }
            } catch (IOException e) {
                log.warn("event=coach_terms_unavailable reason={}", e.getClass().getSimpleName());
                return List.of();
            }
            log.warn("event=coach_terms_unavailable reason=MISSING");
            return List.of();
        }
    }
}
