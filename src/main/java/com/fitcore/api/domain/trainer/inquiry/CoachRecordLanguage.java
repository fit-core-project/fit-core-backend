package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 식단, 단백질, 체성분, 근력, 운동 여부를 묻는 여러 표현을 CoachIntent 가 아는 말로 바꾼다. 질문을 저장하거나 기록하지 않는다.
 *
 * <p>뜻이 하나일 때만 바꾼다. 총소모처럼 공유하지 않는 값, 조언, 두 가지를 함께 물은 말, 회원을 찾는 말은 그대로 두어 CoachIntent 가
 * 되묻게 한다. 벤치프레스가 아닌 종목은 벤치프레스로 바꾸지 않고, 답할 수 없는 종목으로 읽히게 한다.
 */
final class CoachRecordLanguage {
    /** 낱말 사이. 붙여 쓰거나 문장부호를 넣어도 같은 말이다. */
    private static final String GAP = "[^\\p{L}\\p{N}]{0,3}";
    private static final String ADVERB = "(?:(?:좀|조금씩?|많이|더|덜|잘|안|못|얼마나|계속|꾸준히|점점|확|쫙|쏙|다시|별로|진짜|정말|요즘|최근에?"
        + "|아직|또|거의)" + GAP + "){0,3}";
    private static final String PEOPLE = "(?:회원|사람|고객|수강생|분(?![석류기]))";
    /** 부정하는 말. "2주 동안 쉰"의 안은 부정이 아니다. */
    private static final String NOT = "(?<!(?<![운활])동)[안못]" + GAP;
    /** CoachIntent 가 벤치프레스가 아닌 종목으로 읽는 말. 답에는 종목 이름이 나오지 않는다. */
    private static final String OTHER_LIFT = "스쿼트";

    private record Rule(Pattern said, String meaning) {
        Rule(String said, String meaning) {
            this(Pattern.compile(said), meaning);
        }
    }

    private static final List<Rule> SPELLING = List.of(
        new Rule("킬로그램", "kg"), new Rule("킬로(?!칼로리)", "키로"),
        new Rule("(?<![가-힣])벤프|밴치", "벤치"), new Rule("(?<![a-z])in ?body(?![a-z])|인보디", "인바디"),
        new Rule("(?<![고저])단백(?![질뇨])|프로테인", "단백질"),
        // 붙여 읽으면 "동안 늘었어"가 "안 늘었어"로, "동안 나온"이 "안 나온"으로 보인다.
        new Rule("(?<![운활])동안" + GAP + "(?=늘(?![가-힣]{0,4}" + GAP + PEOPLE + ")|나[오온]|오는|온)", "동안에 "));

    /** 변형 동작은 무게가 크게 달라 바벨 벤치프레스 기록으로 답할 수 없다 (CoachHealthTools 의 BENCH 와 같은 기준). */
    private static final Rule BENCH_VARIANT = new Rule("(?:인클라인|디클라인|덤벨|스미스(?:" + GAP + "머신)?|머신|케이블|클로즈" + GAP
        + "그립)" + GAP + "벤치(?:" + GAP + "프레스)?", OTHER_LIFT);

    /** 수업과 예약은 여기서 다루지 않는다. */
    private static final String APPOINTMENT =
        "(?<![a-z])pt(?![a-z])|피티|수업|레슨|세션|예약|일정|스케[줄쥴]|출석|출결|결석|불참|노쇼";
    private static final Pattern IS_APPOINTMENT = Pattern.compile(APPOINTMENT);

    private static final String RESTING = "(?:쉰|쉬는|쉬던|쉬었던|쉬고" + GAP + "있[는던])";
    private static final String SKIPPING = "(?:빼먹은|거른|거르는|건너뛴|건너뛰는|빠진|빠지는)";
    private static final List<Rule> TRAINING = List.of(
        new Rule("스쾃|힙" + GAP + "(?:쓰러|스러|트러)스트|(?:체스트|덤벨)" + GAP + "프레스|인클라인|디클라인|렛" + GAP + "풀|풀" + GAP
            + "다운|(?:시티드|티바|케이블)" + GAP + "로우|(?:카프|레터럴)" + GAP + "레이즈|사레레|(?:덤벨|바벨|해머|암|케이블)" + GAP
            + "컬|(?:덤벨|케이블|체스트)" + GAP + "플라이|푸[쉬시]" + GAP + "업|팔굽혀펴기|친업|플랭크|케틀벨"
            + "|(?<![가-힣])(?:가슴|상체|팔|코어|복근|엉덩이|둔근|유산소)" + GAP + "운동", OTHER_LIFT),
        // 쉬지 않은 회원을 물었는데 쉰 회원으로 답하지 않는다.
        new Rule(NOT + RESTING + "|쉬지" + GAP + "않(?:은|는|던)", "꾸준히 하는"),
        new Rule(NOT + "쉬었|쉬지" + GAP + "않았", "꾸준히 운동했"),
        new Rule(NOT + "쉬고" + GAP + "있", "꾸준히 운동하고 있"),
        new Rule("(운동[을를도]?" + GAP + "(?:한" + GAP + "번도|하루도)?" + GAP + ")" + NOT + SKIPPING, "$1꾸준히 하는"),
        new Rule("(?<!오래|오래 |운동|운동 )(?=" + RESTING + GAP + PEOPLE + ")", "운동 "),
        new Rule("(운동[을를도]?" + GAP + "(?:(?:좀|또|자주|많이|계속)" + GAP + ")?)" + SKIPPING, "$1운동 안 한"),
        new Rule("(운동[을를도]?" + GAP + "(?:(?:좀|또|자주|많이|계속)" + GAP + ")?)(?:빼먹었|걸렀|건너뛰었|빠졌)", "$1안 했"),
        // 이번 주(월요일부터)와 다르다. 답할 수 없는 기간으로 읽히게 한다.
        new Rule("(?<=최근|최근 |지난|지난 )한 ?주(?!에|마다|말)|(?<![가-힣])한 ?주(?=간| ?동안)", "일주일"));
    /** 세트 사이의 휴식이나 다른 뜻의 "쉬었다"는 운동 여부가 아니다. */
    private static final Pattern OTHER_REST = Pattern.compile("세트|휴식|인터벌|쉬는시간|목이?쉬|밥이?쉬|숨");
    private static final List<Rule> RESTED =
        List.of(new Rule("쉬었(?!던)", "운동 안 했"), new Rule("쉬고" + GAP + "있(?![는던])", "운동 안 하고 있"));

    private static final String FOOD = "단백질|프로틴|protein|칼로리|열량|kcal|식단|식사|섭취";
    private static final String BODY = "체중|몸무게|체성분|인바디|골격근|근육|지방";
    private static final Pattern EXCLUDED_RECORD = Pattern.compile("(?:단백질|프로틴|칼로리|열량|식단|체중|몸무게|체지방[률율]?|골격근량?|인바디)"
        + "[은는을를]?" + GAP + "(?:말[고구]|제외하고)");
    private static final Pattern EXCLUDED_BENCH = Pattern.compile("(?:벤치|bench)(?:" + GAP + "(?:프레스|press))?[은는이가을를]?" + GAP
        + "(?:말[고구]|빼고|제외(?:하고|하면|한)?|아니[고라]|아닌(?=" + GAP + "(?:다른|종목|운동))|대신|이외|외에)도?");
    private static final Pattern OTHER_RECORD = Pattern.compile(FOOD + "|" + BODY + "|" + APPOINTMENT);

    /** "목표를 넘긴 회원"처럼 회원을 찾는 말. 고른 한 명의 기록이 답이 되지 않도록 더 바꾸지 않는다. */
    private static final Pattern FINDS_PEOPLE = Pattern.compile("(?:[는던힌]|(?<!선택)[한된]|늘어난|늘은|강해진|떨어진|올라간|내려간|오른|줄어든"
        + "|넘은|넘긴|채운|빠진|찐|뺀|붙은|쉰)" + GAP + PEOPLE);

    private static final String LOST_OR_GAINED = "(?:빠(?:졌|진|지고|지긴|지는" + GAP + "(?:중|거|것|게|추세))|뺐|쪘|찐|찌고|찌는" + GAP
        + "(?:중|거|것|게|추세)|붙었)";
    private static final List<Rule> BODY_CHANGE = List.of(
        new Rule("(?<![가-힣\\d])살(?=[이은도]?" + GAP + ADVERB + LOST_OR_GAINED + ")", "체중"),
        new Rule("(?<![가-힣])지방(?=[이은도]?" + GAP + ADVERB + "빠(?:졌|진|지고))", "체지방"),
        new Rule("근육(?=[이은도]?" + GAP + ADVERB
            + "(?:늘(?:었|고|어났)|줄(?:었|고|어들)|붙(?:었|고)|빠(?:졌|지고)|증가했|감소했|커졌))", "근육량"),
        new Rule("근손실(?=[이은도]?" + GAP + ADVERB + "(?:왔|온|있|났|생겼))", "근육량 감소"));
    /** 빠지거나 찐 키로는 체중이다. 드는 무게를 함께 말했으면 어느 쪽인지 알 수 없다. */
    private static final Rule KILOS = new Rule("(?<=키로|kg)(?=(?:이나|정도|쯤)?" + GAP + ADVERB + "(?:빠졌|빠진|뺐|쪘|찐))", " 체중 ");
    private static final Pattern LOAD = Pattern.compile("벤치|bench|중량|무게|볼륨");

    private static final Pattern BENCH = Pattern.compile("(?:벤치|bench)(?:" + GAP + "(?:프레스|press))?");
    private static final List<Rule> BENCH_STATE = List.of(
        new Rule("막힌", "정체된"), new Rule("막혔", "정체됐"), new Rule("막혀", "정체돼"),
        new Rule("답보|지지부진|주춤|고착", "정체"),
        new Rule(NOT + "(?:오르|올라|올랐)|오르[지질]" + GAP + "(?:않|못)|못" + GAP + "(?:늘|올[리렸려])", "정체 $0"),
        new Rule("(?<!자)세졌|강해졌|약해졌|떨어졌|떨어지고|내려갔|내려가고", "변화 $0"));
    /** 마지막으로 한 날, 한 횟수, 최고 무게. 모두 벤치프레스 기록에 들어 있다. */
    private static final Pattern BENCH_FACT = Pattern.compile("마지막(?!세트)|언제(?:했|쳤|들었|한[거게것건날])"
        + "|(?:했던|한|친|든)(?:날짜|[거게것건날])[은는이가]?(?:언제|며칠)|(?:며칠|몇[일번회])(?:이나|정도)?(?:했|쳤|들었)"
        + "|맥스|max|최대(?!한)|원알엠|원랩");

    private static final String KCAL = "(?:칼로리|열량|kcal)";
    private static final Pattern ENERGY = Pattern.compile(KCAL);
    /** 먹은 열량이나 그 목표를 물은 말. "김밥 몇 칼로리야"처럼 음식 하나를 물은 말은 회원의 기록이 아니다. */
    private static final Pattern INTAKE = Pattern.compile("목표|타[겟깃]|target|식단|식사|끼니|섭취|공유(?:한|된|받은)"
        + "|먹은(?:게|거|것|걸|건|양|음식|" + KCAL + ")|" + KCAL + "[을를]?(?:이?나|얼마나|정도|다)?먹었(?!으면)|총" + KCAL
        + "|" + KCAL + "(?:합계|총합|총량)|" + KCAL + "[가-힣]{0,4}(?:넘(?!치)|오버|채[웠우]|충족|달성|미달)");
    /** 이미 적자라고 했거나, 공유하지 않는 총소모이거나, 조언이거나, 트레이너 자신의 것이거나, 다른 것을 함께 물은 말. */
    private static final Pattern NOT_ONLY_INTAKE = Pattern.compile("적자|결손|디피싯|deficit"
        + "|소모|소비|태[운웠우]|기초대사|대사량|유지칼로리|tdee|bmr"
        + "|추천|권장|적정|레시피|[저고]칼로리|(?:많|적|높|낮)은(?:음식|메뉴|식품|간식)|(?:먹어|섭취해|맞춰|잡아|정해)야"
        + "|줄[이일여]|늘[리릴려]|낮[추출춰]|높[이일여]|올[리릴려]|내[리릴려]|[면게]좋|좋을까|[잡할]을?까"
        + "|어떻게(?:정|계산|맞|잡)|계산(?:법|되|하는)|(?<!안)내(?:칼로리|열량|목표|식단|섭취)"
        + "|단백질|프로틴|protein|탄수|당류|나트륨|운동|볼륨|벤치|bench|" + BODY + "|" + APPOINTMENT);

    private CoachRecordLanguage() {
    }

    static String normalize(String question) {
        String text = Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("\\s+", " ");
        text = apply(List.of(BENCH_VARIANT), apply(SPELLING, text));
        if (!IS_APPOINTMENT.matcher(compact(text)).find()) {
            text = apply(TRAINING, text);
            if (!OTHER_REST.matcher(compact(text)).find()) text = apply(RESTED, text);
        }
        text = withoutExcluded(text);
        if (FINDS_PEOPLE.matcher(text).find()) return text;

        text = apply(BODY_CHANGE, text);
        if (!LOAD.matcher(text).find()) text = apply(List.of(KILOS), text);
        return energy(bench(text));
    }

    /** "벤치 말고"라고 했으면 벤치프레스로 답하지 않는다. 남은 말이 식단이나 체성분이면 그것을, 아니면 다른 종목을 물은 것이다. */
    private static String withoutExcluded(String text) {
        String asked = EXCLUDED_RECORD.matcher(text).replaceAll(" ");
        Matcher bench = EXCLUDED_BENCH.matcher(asked);
        if (!bench.find()) return asked;
        String rest = bench.replaceAll(" ");
        return OTHER_RECORD.matcher(compact(rest)).find() ? rest : bench.replaceAll(OTHER_LIFT + " ");
    }

    private static String bench(String text) {
        if (!BENCH.matcher(text).find()) return text;
        String asked = apply(BENCH_STATE, text);
        return BENCH_FACT.matcher(compact(asked)).find() ? BENCH.matcher(asked).replaceFirst("$0 중량") : asked;
    }

    /** 열량을 목표와 비교하는 답은 칼로리 적자 하나뿐이다. 그 답이 적자를 계산할 수 없는 이유와 빠진 식단을 스스로 밝힌다. */
    private static String energy(String text) {
        String said = compact(text);
        boolean clear = INTAKE.matcher(said).find() && !NOT_ONLY_INTAKE.matcher(said).find();
        return clear ? ENERGY.matcher(text).replaceFirst("$0 적자") : text;
    }

    private static String apply(List<Rule> rules, String text) {
        for (Rule rule : rules) text = rule.said().matcher(text).replaceAll(rule.meaning());
        return text;
    }

    private static String compact(String text) {
        return text.replaceAll("[^\\p{L}\\p{N}]+", "");
    }
}
