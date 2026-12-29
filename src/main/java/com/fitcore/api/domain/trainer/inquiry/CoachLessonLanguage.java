package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 코치가 PT 일정, 출석, 남은 횟수를 묻는 입말을 CoachIntent 가 이미 아는 말로 바꾼다. 주제나 기간을 정하지 않으며, 질문을
 * 저장하거나 기록하지 않는다.
 *
 * <p>뜻이 같은 말로만 바꾼다. 말하지 않은 기간을 채우지 않고, 이름이나 모르는 말을 지우지 않는다. 남은 말 때문에 되물어야 하는
 * 질문은 바꾼 뒤에도 되묻는다. 운동, 체중, 식단처럼 다른 주제가 섞인 질문은 받은 그대로 돌려준다.
 *
 * <p>"와?"나 "빠졌어?"처럼 PT 라고 하지 않으면 다른 뜻일 수 있는 말은 질문 전체가 아는 말일 때만 바꾼다. 그래서 "택배 언제
 * 와?"나 알아보지 못한 이름의 질문을 고른 회원의 일정으로 답하지 않는다.
 */
final class CoachLessonLanguage {

    /** 패턴의 띄어쓰기는 있어도 없어도 된다. */
    private record Rule(Pattern pattern, String replacement) {
    }

    private static final String LESSON = "(?:(?<![a-z])pt(?![a-z])|피티|레슨|수업|세션)";
    private static final String BOOKING = "(?:" + LESSON + "|예약|일정|스케[줄쥴]|시간표)";
    private static final String JOSA = "(?:이|가|은|는|을|를|에|도)?";
    private static final String PEOPLE = "(?:회원|사람|고객|수강생|분(?![명석류기]))";
    private static final String MOST = "(?:가장|제일|젤)";
    private static final String STILL = "(?:(?:아직|아예|전혀|하나도|한 번도) )?";
    /** 묻는 말의 끝. */
    private static final String ASKS = "(?:어요?|나요?|니|냐|지요?|죠|는지)";

    /** 한 낱말이라도 있으면 PT 이야기로 바꾸지 않는다. "살 빠졌어?"와 "운동 빠졌어?"는 수업 불참이 아니다. */
    private static final Pattern OTHER_SUBJECT = words("운동|워크아웃|(?<!퍼스널 )트레이닝|훈련|헬스|벤치|스쿼트|데드|런지|풀업"
        + "|턱걸이|상체|하체|어깨|중량|무게|근력|근육|골격근|볼륨|1rm|체중|몸무게|체성분|체지방|인바디|bmi|감량|(?<![가-힣])살"
        + "|키로|킬로|kg|칼로리|열량|kcal|단백질|프로틴|식단|식사|영양|섭취|정체");

    // ---------------------------------------------------------------- 기간

    private static final String LASTING = "(?= (?:뒤|후|전|동안|간|치|사이|연속))";
    /** 답할 수 없는 기간도 바꾼다. 알아듣지 못하면 오늘이나 이번 달의 답이 나가고, 알아들으면 되묻는다. */
    private static final List<Rule> PERIODS = List.of(
        rule("(?<![가-힣])요번(?= (?:주|달))", "이번"),
        rule("(이번|다음|지난|저번) 한 주", "$1 주"),
        rule("(이번|다음) 한 달", "$1 달"),
        rule("(?<![가-힣\\d])(?:차주|익주)(?!인)", "다음 주"),
        rule("(?<![가-힣])(?:금월|당월)(?!요일|욜)", "이번 달"),
        rule("(?<![가-힣])(?:담 달|익월)(?!성)", "다음 달"),
        rule("(?<![가-힣])(?:다음 다음|담 담|다담) 주", "다다음 주"),
        rule("(?<![가-힣])(?:낼|명일)(?=[은는도]?(?:[^가-힣]*$| (?:" + BOOKING + "|누구|누가|몇|언제|첫|막|마지막)))", "내일"),
        rule("(?<![가-힣])글피", "3일 뒤"),
        rule("(?<![가-힣])이틀" + LASTING, "2일"),
        rule("(?<![가-힣])사흘" + LASTING, "3일"),
        rule("(?<![가-힣])나흘" + LASTING, "4일"),
        rule("(?<![가-힣])열흘" + LASTING, "10일"),
        rule("(?<![가-힣])한 주" + LASTING + "|(?<=최근 )한 주", "일주일"),
        rule("(?<![가-힣])두 달(?!력|성)", "2달"),
        rule("(?<![가-힣])(?:네|넉) 달(?!력|성)", "4달"),
        rule("(?<![가-힣])다섯 달(?!력|성)", "5달"),
        rule("(?<![가-힣])(?:여섯 달(?!력|성)|반년)", "6달"));

    private static final String MONTH = "(1[0-2]|0?[1-9])";
    private static final String DAY = "(3[01]|[12]\\d|0?[1-9])";
    /**
     * 숫자로만 적은 날짜. 여기서는 오늘을 모르므로 요일로 바꾸지 않고 날짜라는 것만 드러낸다. 그대로 두면 문장부호와 함께
     * 사라져 오늘 일정으로 답하게 된다. "3/10 남았어"나 "1-2회"는 날짜가 아니다.
     */
    private static final List<Rule> DATES = List.of(
        rule("(?<![\\d/.])(?:\\d{2,4}/)?" + MONTH + "/" + DAY + "(?![\\d/]| (?:남|회|번|개|건|명|시|분|%|퍼센트|점|정도|이상|이하|완료|진행"
            + "|소진|사용|차감))(?:일(?!정))?", "$1월 $2일 "),
        rule("(?<![\\d./:~-])(?:\\d{2,4}[.-] )?" + MONTH + "[.-] " + DAY + "(?!\\d)(?=[.]? (?:$|[(~]|[월화수목금토일](?:요일|욜)"
            + "|일(?!정)|에(?!서)|은|는|날|부터|까지|" + BOOKING + "))(?:일(?!정))?", "$1월 $2일 "));

    // ---------------------------------------------------------------- 사람과 말끝

    /** 고른 회원을 가리키는 말. 회원을 고르지 않았으면 전체 일정으로 답하지 않고 고르라고 하게 된다. */
    private static final List<Rule> PEOPLE_AND_ENDINGS = List.of(
        rule("(?<![가-힣])(?:그분(?!들)|[걔쟤](?!네)|[이그] 친구(?!들))", "이 회원"),
        rule("(언제|몇 시)쯤", "$1"),
        rule("누구(?:신지|실지)", "누구인지"),
        rule("누구(?:시(?:죠|지요?|냐|니)|신가요?|세요|실까요?)", "누구야"),
        rule("(누구|언제|몇 (?:시|개|건|명))(?:이|이었|였)?(?:더라|던가요?)", "$1였지"),
        rule("(있었|없었|잡혔)(?:지요?|죠|던가요?|더라|던지|을까요?)", "$1나"),
        rule("(있|없)(?:던가요?|더라|으려나요?|는가요?|겠지요?|지요|죠|는 (?:거야|거지|거죠|건가요?))", "$1나"));

    // ---------------------------------------------------------------- 출석

    /** 안/못 뒤에 쓰는 "나온", "왔" 등. */
    private static final String CAME_BEFORE_NOUN = "(?:나온|온|나오신|오신)";
    private static final String CAME = "(?:나왔|왔|나오셨|오셨)";
    private static final String MISSED_BEFORE_NOUN = "(?:빠진|빠지신|빼먹은|빼먹으신|짼|펑크(?:를)? [낸난])";
    private static final String MISSED = "(?:빠졌|빠지셨|빼먹었|빼먹으셨|쨌|펑크(?:를)? [냈났])";

    /** 출석을 견주는 말. 낮은 쪽 비교 하나만 답할 수 있으므로 많고 적음을 묻는 말은 비율로 바꾸지 않는다. */
    private static final List<Rule> COMPARISONS = List.of(
        rule(MOST + " (?:많이|자주) (?:" + MISSED_BEFORE_NOUN + "|(?:안|못) " + CAME_BEFORE_NOUN + ") (?=" + PEOPLE + ")",
            "불참 가장 많은 "),
        rule(MOST + " (?:" + LESSON + "(?:에|을|를)? )?(?:안|못) (?:" + CAME_BEFORE_NOUN + "|나오는|오는|나왔던|왔던) (?=" + PEOPLE + ")",
            "출석률 가장 낮은 "),
        rule("(?:출석(?:을)? " + MOST + "|" + MOST + " 출석(?:을)?) (?:안|못) (?:한|하는|하신|했던) (?=" + PEOPLE + ")",
            "출석률 가장 낮은 "),
        rule("(?<=누가 |누구 )(.{0,12})" + MOST + " (?:안|못) " + CAME + ASKS, "$1출석률 가장 낮아"));
    /** 출석률이라고 말한 질문에만 쓴다. */
    private static final List<Rule> LOWEST = List.of(
        rule("((?:출석|참석|출결)[률율]?" + JOSA + ") (?:밑?바닥|꼴지|최하(?!위)|맨 (?:밑|아래|끝|뒤))", "$1 꼴찌"),
        rule("(?:최저|꼴찌|꼴등|최하위)(?:인|이신|이던|이었던|였던|[을를] (?:친|찍은|기록한)) (?=" + PEOPLE + ")", "가장 낮은 "),
        rule("저조(?:했던|하던|하신|하셨던)", "저조한"),
        rule("낮(?:았던|던|으신|으셨던)", "낮은"),
        rule("안 좋(?:았던|던|으신)", "안 좋은"),
        rule("통틀어(?:서)?|통틀면|합쳐서|합산해서", ""));
    private static final Pattern RATED = words("출석|참석|출결");

    /** "수업 빠진"처럼 무엇에 빠졌는지 말한 불참. "안 온 회원"은 활동이 없는 회원을 찾는 말로 이미 쓰고 있어 두고 본다. */
    private static final String LESSON_THEN = "(" + LESSON + JOSA + ") ((?:(?:또|자주|많이|계속|한 번도|몇 번(?:이나)?) )?(?:안 )?)";
    private static final List<Rule> LESSON_ABSENCES = List.of(
        rule(LESSON_THEN + MISSED_BEFORE_NOUN, "$1 $2불참한"),
        rule(LESSON_THEN + MISSED, "$1 $2불참했"),
        rule("(" + LESSON + JOSA + ") (?:안|못) " + CAME_BEFORE_NOUN + "(?! " + PEOPLE + ")", "$1 불참한"),
        rule("(" + LESSON + JOSA + ") (?:안|못) " + CAME, "$1 불참했"));

    /** 몇 번인지, 그런 적이 있는지 물어야 불참이다. "이번 달 많이 빠졌어?"는 체중일 수 있다. */
    private static final Pattern COUNTED = words("한 번도|몇 (?:번|회)|\\d (?:번|회)|적|횟수|자주|(?:말|연락|얘기|통보)도? 없이|무단");
    private static final List<Rule> MISSES = List.of(
        rule("(?<![가-힣])" + MISSED_BEFORE_NOUN, "불참한"),
        rule("(?<![가-힣])" + MISSED, "불참했"));
    /** 말없이 안 온 것이 노쇼다. */
    private static final String NO_NOTICE = "(?:(?:말|연락|얘기|통보)도? 없이|무단으로)";
    private static final List<Rule> VISITS_MISSED = List.of(
        rule(NO_NOTICE + " (?:안|못) " + CAME_BEFORE_NOUN, "노쇼한"),
        rule(NO_NOTICE + " (?:안|못) " + CAME, "노쇼했"),
        rule("(?<![가-힣])(?:안|못) " + CAME_BEFORE_NOUN + "(?! " + PEOPLE + ")", "불참한"),
        rule("(?<![가-힣])(?:안|못) " + CAME, "불참했"));
    private static final String STEADILY = "(?:(?:안 빠지고|잘|꾸준히|빠짐없이|성실하게|성실히|제대로|매번) )+";
    private static final List<Rule> VISITS_MADE = List.of(
        rule("(?<![가-힣])" + STEADILY + CAME, "출석했"),
        rule("(?<![가-힣])" + STEADILY + "(?:나오고|오고|나오시고|오시고)", "출석하고"),
        rule("(?<![가-힣])" + STEADILY + "(?:나와|와)(?=요?[^가-힣]*$)", "출석해"),
        rule("(몇 (?:번|회)(?:이나|정도)?) " + CAME, "$1 출석했"));

    // ---------------------------------------------------------------- 남은 횟수

    private static final String TAKE_MORE = "(?:받을|들을|할|올|나올|쓸) 수 있";
    /** 앞으로 더 받을 수 있는 횟수가 남은 횟수다. 기간을 말했으면 예약할 수 있는 횟수일 수 있어 바꾸지 않는다. */
    private static final List<Rule> REMAINING = List.of(
        rule("몇 (?:번|회|개)(?:이나|정도)? 더 " + TAKE_MORE, "몇 번 남았"),
        rule("(앞으로 .{0,12})몇 (?:번|회|개)(?:이나|정도)? " + TAKE_MORE, "$1몇 번 남았"));
    private static final List<Rule> USED_UP = List.of(
        rule("((?:" + LESSON + "|횟수)권?" + JOSA + ") (?:(?:벌써|이제|거의|아직) )?다 (?:썼|써 가|쓰)", "$1 소진했"),
        rule("((?:" + LESSON + "|횟수)권?" + JOSA + ") (?:(?:벌써|이제|거의|아직) )?다 쓴", "$1 소진한"));

    // ---------------------------------------------------------------- 일정

    private static final String NOT_TENTATIVE = "(?<![안못] )";
    private static final String BOOKED_THING = "(?:거|것|건|예약|수업|일정|레슨)?(?:은|는|을|를)?";
    private static final String BEGINS_OR_ENDS = "(?:(?:시작|종료)(?:(?:하|되|이)?(?:나요?|니|냐|지요?|죠|야|예요|에요)|[해돼]요?"
        + "|[했됐]" + ASKS + ")|끝(?:나(?:나요?|니|냐|지요?|죠|요)?|났" + ASKS + ")|마(?:치(?:나요?|니|지요?|죠)|쳐요?|쳤" + ASKS + "))";
    private static final String PUT_BEFORE_NOUN = "(?:넣은|넣으신|짠|짜신|정한|정하신|채운|올린)";
    private static final String PUT = "(?:넣었|넣으셨|짰|짜셨|정했|정하셨|채웠|올렸)";
    /** 예약, 일정, 수업을 말한 질문에만 쓴다. */
    private static final List<Rule> BOOKINGS = List.of(
        // 일정에는 취소한 예약이 처음부터 없다. 취소한 것만 보여 달라는 말은 남긴다.
        rule("취소(?:된|한|됐던|했던) " + BOOKED_THING + " (?:빼고|빼면|제외하고|제외하면|말고)"
            + " ((?:(?:뭐|누구|누가|몇 (?:개|건|명))(?:가|이)? )?)남(?:았|아 있)", "$1있"),
        rule("취소(?:된|한|됐던|했던) " + BOOKED_THING + " (?:빼고|빼면|제외하고|제외하면|말고)", ""),
        rule(NOT_TENTATIVE + "잡혀 있", "있"),
        rule(NOT_TENTATIVE + "잡힌 (?:거|게|것|건)(?:이|가|은|는)? (?=있|없)", ""),
        rule(NOT_TENTATIVE + "잡(?:혔|아 (?:놨|놓았|뒀|두었))", "있었"),
        rule(NOT_TENTATIVE + "잡아 (?:놓은|둔)", "있는"),
        rule("(?<![가-힣])뭐(?:뭐)?(?:가)? (?=있|없)", ""),
        rule("(" + BOOKING + JOSA + ") 뭐(?:야|예요|에요|지|니|냐|죠|였지|였어)(?![가-힣])", "$1 알려줘"),
        // 비어 있는 시간을 찾는 질문은 남긴다. 일정이 없는지 묻는 말과 일정이 없는 회원만 바꾼다.
        rule("(" + BOOKING + JOSA + ") (?:텅 )?(?:비어 있|비었)(?=" + ASKS + ")", "$1 없"),
        rule("(" + BOOKING + JOSA + ") " + STILL + "(?:텅 )?(?:빈|비는|비어 있는) (?=" + PEOPLE + ")", "$1 없는 "),
        rule("예약 전인 (?=" + PEOPLE + ")", "예약 없는 "),
        rule("(" + BOOKING + JOSA + " " + STILL + ")(안|못) " + PUT_BEFORE_NOUN, "$1$2 잡은"),
        rule("(" + BOOKING + JOSA + " " + STILL + ")(안|못) " + PUT, "$1$2 잡았"),
        rule("(" + BOOKING + JOSA + " " + STILL + ")(?:잡|잡히|넣|짜|정하|채우|올리)지[는도를]? (?:않은|않으신|못한|못하신)", "$1안 잡은"),
        rule("(" + BOOKING + JOSA + " " + STILL + ")(?:잡|잡히|넣|짜|정하|채우|올리)지[는도를]? (?:않았|못했)", "$1안 잡았"),
        rule("예약(?:을)? 하지[는도를]? (?:않은|않으신|못한|못하신)", "예약 안 한"),
        rule("몇 시(?:에|부터|까지)? " + BEGINS_OR_ENDS + "(?![가-힣])", "몇 시야"),
        rule("몇 시(?:에|부터|까지)? (?:시작하|시작되|종료되|끝나|마치)는지", "몇 시인지"),
        rule("(?<![가-힣])(?:쭉|쫙|싹|죄다) (?=보여|알려|말해|정리|뽑아|봐)", ""),
        rule("(?<![가-힣])봐(?= (?:줘|주세요|줄래|주실래))", "보여"));
    private static final Pattern BOOKS = words(BOOKING);

    /** 답은 시작한 순서로 늘어놓으므로 하루의 첫 수업과 마지막 수업은 그날 일정에서 바로 보인다. 생애 첫 수업은 아니다. */
    private static final List<Rule> SLOTS = List.of(
        rule("(?:맨 )?(?:첫|처음|마지막|막)(?: 번째)? (?:타임|" + BOOKING + ")(?!인|이신|받는|하는)", "수업"),
        rule("몇 타임", "수업 몇 개"));
    private static final Pattern ONE_DAY = words("오늘|금일|내일|[월화수목금토일](?:요일|욜)");

    // ---------------------------------------------------------------- 온다는 말

    private static final String PERIOD = "(?:오늘|금일|내일|모레|(?:이번|다다음|다음|지난|저번) 주(?:말)?|담 주|금주|(?:이번|다음|지난|저번) 달"
        + "|이달|전월|일주일|보름|\\d+ (?:개월|달|주|월|일)|[월화수목금토일](?:요일|욜)(?:날)?)";
    /** CoachIntent 가 이름을 부른 질문으로 알아보는 말과 같아야 한다. 더 넓으면 이름을 말한 질문이 전체 일정으로 샌다. */
    private static final String CALLED = "(?!회원|고객|선생|코치|트레이|관장|우리|해당|선택|모든|전체|어떤|이번|오늘|최근|지난|다음|신규|기존|담당"
        + "|여자|남자|남은|[월화수목금토일](?:요일|욜))[가-힣]{1,3}[가-힣&&[^는한된힌던]] (?:회원님?|님|씨)(?!들)";
    private static final String PERSON = "(?:" + CALLED + "|[이그] 회원(?!들)|이분|이 사람|해당 회원|선택[한된] 회원|얘|" + PEOPLE
        + "님?들?|누구(?:누구)?|누가|몇 명)";
    private static final Pattern SAID_PERIOD = words(PERIOD);
    private static final Pattern SAID_PERSON = words("(?<![가-힣])" + PERSON);

    /** 낱말의 시작이거나 묻는 말에 붙여 쓴 곳. "가져와", "돌아오는"은 온다는 말이 아니다. */
    private static final String COMING = "(?<![안못] )(?:(?<![가-힣])|(?<=누가|누구|언제|시에|몇 시|몇 명|명이))나?";
    private static final Pattern COMES = words(COMING + "(?:와요?|오셔요?|오세요|오십니까|옵니까|오시?(?:나요?|니|냐|지요?|죠|는가요?|려나요?)"
        + "|온대요?|오신대요?|올까요?|오실까요?|오기로 (?:했|돼 있|되어 있)" + ASKS + ")(?=[^가-힣a-z0-9]*$| [?!.~])");
    private static final Pattern WHETHER_COMES = words(COMING + "오시?는지");
    private static final Pattern COMING_PEOPLE = words(COMING + "(?:오시?는|올|오실|오기로 한) (?=" + PEOPLE + ")");

    /** 질문 전체가 아는 말인지 볼 때만 쓴다. 여기에 없는 말이 하나라도 있으면 뜻을 넘겨짚지 않는다. */
    private static final Pattern KNOWN = words("(?<![\\p{L}\\p{N}])(?>(?:" + PERIOD + "|" + PERSON
        + "|언제(?:언제)?|몇 (?:시|번|회|개|건)|\\d+ (?:번|회)|최근|지난|요즘|요새|앞으로|혹시|그럼|그러면|그리고|근데|아직|이제|벌써|다시|또|좀|총"
        + "|한 번도|자주|많이|계속|동안|사이|간|중|말도? 없이|" + LESSON + "|일정|예약|출석(?:했|하고|해)?|불참[한했]|노쇼[한했]"
        + "|적|날|게|거|건|것|횟수|있었|있|없었|없|남았|안|못|알려|보여|말해|궁금해)"
        + "(?:이에요|이예요|예요|에요|이야|이지|이죠|인지|인가요?|야|었|" + ASKS + "|네요?|을까요?|습니까|는|던|줘요?|주세요|줄래요?|이나|정도"
        + "|에서|에는|에도|에|엔|은|이랑|이|랑|과|하고|부터|까지|가|을|를|도|만|의|요)*)+(?![\\p{L}\\p{N}])");
    private static final Pattern LETTER = Pattern.compile("[\\p{L}\\p{N}]");

    private CoachLessonLanguage() {
    }

    static String normalize(String question) {
        // 웃음과 울음은 뜻이 없다. NFKC 가 첫가끝 자모로 바꾸기 전에 지운다.
        String text = Normalizer.normalize(question.replaceAll("[ㅋㅎㅠㅜ]+", " "), Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
        if (OTHER_SUBJECT.matcher(text).find()) return question;

        text = apply(PEOPLE_AND_ENDINGS, apply(DATES, apply(PERIODS, text)));
        text = apply(COMPARISONS, text);
        if (RATED.matcher(text).find()) text = apply(LOWEST, text);
        text = absences(apply(LESSON_ABSENCES, text));
        if (!SAID_PERIOD.matcher(text).find()) text = remaining(apply(USED_UP, text));
        if (ONE_DAY.matcher(text).find()) text = apply(SLOTS, text);
        // 바꾸면서 새로 생긴 "있었지" 같은 말끝도 정리한다.
        if (BOOKS.matcher(text).find()) text = apply(PEOPLE_AND_ENDINGS, apply(BOOKINGS, text));
        return visits(text).replaceAll(" +", " ").strip();
    }

    private static String absences(String text) {
        boolean counted = COUNTED.matcher(text).find();
        String changed = counted ? apply(MISSES, text) : text;
        if (counted || SAID_PERIOD.matcher(text).find()) changed = apply(VISITS_MISSED, changed);
        return onlyIfKnown(text, apply(VISITS_MADE, changed));
    }

    private static String remaining(String text) {
        String changed = apply(REMAINING, text);
        return BOOKS.matcher(text).find() ? changed : onlyIfKnown(text, changed);
    }

    /**
     * 회원이 온다는 말은 수업이 있다는 말이다. 언제인지 말했을 때만 바꾸고, 누가 오는지 빠졌으면 고른 회원 이야기이므로 그렇게
     * 적는다. 회원을 고르지 않았으면 전체 일정으로 답하지 않고 고르라고 하게 된다.
     */
    private static String visits(String text) {
        if (!SAID_PERIOD.matcher(text).find()) return text;
        String lesson = (SAID_PERSON.matcher(text).find() ? "" : "이 회원 ") + "수업 있";
        String changed = COMES.matcher(text).replaceAll(lesson + "어");
        changed = WHETHER_COMES.matcher(changed).replaceAll(lesson + "는지");
        return onlyIfKnown(text, COMING_PEOPLE.matcher(changed).replaceAll("수업 있는 "));
    }

    private static String onlyIfKnown(String text, String changed) {
        return changed.equals(text) || LETTER.matcher(KNOWN.matcher(changed).replaceAll("")).find() ? text : changed;
    }

    private static String apply(List<Rule> rules, String text) {
        for (Rule rule : rules) text = rule.pattern().matcher(text).replaceAll(rule.replacement());
        return text;
    }

    private static Rule rule(String pattern, String replacement) {
        return new Rule(words(pattern), replacement);
    }

    private static Pattern words(String pattern) {
        return Pattern.compile(pattern.replace(" ", " ?"));
    }
}
