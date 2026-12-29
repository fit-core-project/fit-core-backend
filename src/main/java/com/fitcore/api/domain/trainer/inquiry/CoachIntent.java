package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 질문을 정해진 주제와 기간으로 바꾼 결과. 모델, 네트워크, DB, 로그를 쓰지 않고 질문 원문이나 이름을 담지 않는다.
 *
 * <p>certain 이면 topics 는 하나뿐이고 그 주제로 답한다. 아니면 topics 는 가능한 주제이고 concepts 가 모델에 보낼 수 있는
 * 전부다. 묻지 않은 기간이나 종목으로 바꿔 답하지 않으며, 그럴 수밖에 없으면 block 에 이유를 담는다.
 *
 * <p>ranking 은 회원 전체를 비교하는 질문일 때만 있고 그때 topics 는 비어 있다. 그래서 모델의 후보가 될 수 없다.
 */
record CoachIntent(List<Topic> topics, boolean certain, Set<Concept> concepts, When period, Who who, boolean named,
                   Block block, Ranking ranking) {

    /** 답의 주제. 이름이 응답의 topic 이고, 다음 질문의 context 로 돌아온다. */
    sealed interface Subject {
        String name();

        Period usual();

        String sample();

        /** 이 주제의 답에 붙을 수 있는 기간인지. 아니면 우리가 준 context 가 아니다. */
        boolean allows(When period);

        static Subject of(String value) {
            for (Ranking each : Ranking.values()) {
                if (each.name().equals(value)) return each;
            }
            return Topic.of(value);
        }
    }

    /** 답의 기간. 이름이 응답의 period 이고, 다음 질문의 context 로 돌아온다. */
    sealed interface When {
        String name();

        static When of(String value) {
            for (Day each : Day.values()) {
                if (each.name().equals(value)) return each;
            }
            return Period.of(value);
        }
    }

    /** 누구의 기록이 필요한지. MEMBER 는 고른 연결이 꼭 있어야 하고, AGENDA 는 없으면 트레이너의 전체 일정이다. */
    enum Scope { NONE, ROSTER, AGENDA, MEMBER }

    enum Period implements When {
        TODAY("오늘|(?<!입)금일|today"),
        THIS_WEEK("이번주|금주|thisweek"),
        NEXT_WEEK("(?<!다)다음주|담주|nextweek"),
        THIS_MONTH("이번달(?!성)|이달(?![성라리린])|thismonth"),
        LAST_MONTH("(?<!지)지난달|(?<!저)저번달|전월|lastmonth"),
        LAST_14_DAYS("(?<![\\d음로])2주(?!차|뒤|후)|(?<!\\d)14일(?=간|동안|이상|째|넘|사이)|(?:최근|지난)(?:14일|이주|두주)"
            + "|이주일|(?<!모)두주(?=간|일|동안|째|넘)|보름"),
        LAST_3_MONTHS("(?<!\\d)(?:3개월|3달)(?!차|뒤|후)|(?<!주)세달|석달|삼개월|last3months");

        private final Pattern pattern;

        Period(String pattern) {
            this.pattern = Pattern.compile(pattern);
        }

        static Period of(String value) {
            return exact(values(), value);
        }
    }

    /** 이번 주나 다음 주의 하루. PT 일정에만 쓴다. 여기서는 오늘이 언제인지 보지 않는다. 날짜는 CoachDayTools 가 정한다. */
    enum Day implements When {
        THIS_WEEK_MON, THIS_WEEK_TUE, THIS_WEEK_WED, THIS_WEEK_THU, THIS_WEEK_FRI, THIS_WEEK_SAT, THIS_WEEK_SUN,
        NEXT_WEEK_MON, NEXT_WEEK_TUE, NEXT_WEEK_WED, NEXT_WEEK_THU, NEXT_WEEK_FRI, NEXT_WEEK_SAT, NEXT_WEEK_SUN;

        private static final String NAMES = "월화수목금토일";

        static Day of(When week, String name) {
            return values()[NAMES.indexOf(name) + (week == Period.NEXT_WEEK ? NAMES.length() : 0)];
        }

        Period week() {
            return ordinal() < NAMES.length() ? Period.THIS_WEEK : Period.NEXT_WEEK;
        }
    }

    /** sample 은 되물을 때 보여 줄 질문이다. 그대로 물으면 이 주제로 답해야 한다. */
    enum Topic implements Subject {
        GUIDE(Scope.NONE, false, Period.TODAY, "PT 일정 제안하는 방법 알려줘"),
        UNKNOWN(Scope.NONE, false, Period.TODAY, ""),
        PT_BALANCE(Scope.MEMBER, false, Period.TODAY, "PT 남은 횟수 알려줘"),
        PT_UNSCHEDULED(Scope.ROSTER, false, Period.THIS_WEEK, "이번 주 PT 안 잡힌 회원 알려줘"),
        INACTIVE(Scope.ROSTER, false, Period.LAST_14_DAYS, "최근 2주 동안 운동 안 한 회원 알려줘"),
        AGENDA(Scope.AGENDA, false, Period.TODAY, "오늘 일정 알려줘"),
        /** PT 수업의 완료와 불참은 건강정보가 아니다. 운동 기록까지 읽는 도구라면 민감정보 동의를 스스로 확인한다. */
        ATTENDANCE(Scope.MEMBER, false, Period.THIS_MONTH, "이번 달 출석 알려줘"),
        WORKOUT_DATES(Scope.MEMBER, true, Period.THIS_MONTH, "이번 달 운동한 날 알려줘"),
        BENCH_TREND(Scope.MEMBER, true, Period.LAST_3_MONTHS, "최근 3개월 벤치프레스 추이 알려줘"),
        PLATEAU(Scope.MEMBER, true, Period.LAST_3_MONTHS, "최근 3개월 벤치프레스 정체인지 알려줘"),
        CALORIE_DEFICIT(Scope.MEMBER, true, Period.THIS_WEEK, "이번 주 칼로리 적자 알려줘"),
        PROTEIN_GOAL(Scope.MEMBER, true, Period.THIS_WEEK, "이번 주 단백질 목표 달성 알려줘"),
        BODY_TREND(Scope.MEMBER, true, Period.LAST_3_MONTHS, "최근 3개월 체중 변화 알려줘");

        final Scope scope;
        final boolean health;
        final Period usual;
        final String sample;

        Topic(Scope scope, boolean health, Period usual, String sample) {
            this.scope = scope;
            this.health = health;
            this.usual = usual;
            this.sample = sample;
        }

        static Topic of(String value) {
            return exact(values(), value);
        }

        /** 다음 주를 물을 수 있는 주제. 나머지는 지난 기록이라 아직 오지 않은 기간의 값이 없다. */
        boolean future() {
            return this == PT_BALANCE || this == PT_UNSCHEDULED || this == AGENDA;
        }

        @Override
        public Period usual() {
            return usual;
        }

        @Override
        public String sample() {
            return sample;
        }

        /** 하루는 일정에만 있다. */
        @Override
        public boolean allows(When period) {
            return this == AGENDA || !(period instanceof Day);
        }
    }

    /** 회원 전체를 비교하는 주제. 서버 안에서만 정하므로 모델의 후보인 Topic 에 넣지 않는다. */
    enum Ranking implements Subject {
        LOW_ATTENDANCE(Period.THIS_MONTH, "이번 달 출석률 가장 낮은 회원 알려줘"),
        ROSTER_PLATEAU(Period.LAST_3_MONTHS, "최근 3개월 중량이 정체된 회원 알려줘");

        private final Period usual;
        private final String sample;

        Ranking(Period usual, String sample) {
            this.usual = usual;
            this.sample = sample;
        }

        @Override
        public Period usual() {
            return usual;
        }

        @Override
        public String sample() {
            return sample;
        }

        /** 지난 기록만 비교한다. */
        @Override
        public boolean allows(When period) {
            return period instanceof Period && period != Period.NEXT_WEEK;
        }
    }

    /** 모델에 보낼 수 있는 말 전부. 질문의 글자는 어떤 경우에도 여기에 들어오지 않는다. */
    enum Concept {
        PT("(?<![a-z])pt(?![a-z])|피티|퍼스널|레슨|수업|세션"),
        REMAINING("잔여|남[은아았는음나]|소진"),
        SCHEDULE("일정(?!하게|한지|한가|해)|스케[줄쥴]|예약|캘린더|시간표|약속"
            + "|(?:(?<![a-z])pt|피티|수업|레슨|세션)[이은는가을를]?총?(?:몇시|몇개|몇건|몇명|언제|누구|있|없)"),
        UNBOOKED("미예약|미배정|[안못]잡(?:힌|은|혔|았|아|혀|고|는)"
            + "|(?:예약|일정|스케[줄쥴]|pt|피티|수업)[이가을를도은는]?(?:아직)?[안못][한된했됐하되잡]"
            + "|(?:잡|잡히|예약하|예약되)지는?[않못]"),
        WORKOUT("운동|워크아웃|트레이닝|훈련|헬스|workout"),
        INACTIVE("미활동|비활동|휴면|잠수|뜸[한해]|이탈|안나오|안나온|안오는|안온|오래쉰|오래쉬|쉬고있는|inactive"),
        ATTENDANCE("출석|출결|참석|불참|노쇼|noshow|결석|attendance"),
        BENCH("벤치|bench"),
        TREND("추이|추세|변화|변했|(?<![오하마])늘[었고어]|줄[었고어]|올랐|오르|증가|감소|성장|향상|발전|진전|그래프|트렌드|trend"),
        PLATEAU("정체|플래토|plateau|제자리|멈[춘췄]|안늘|(?<![오하마])늘지[를가는]?않|그대로"),
        ENERGY("칼로리|열량|에너지|kcal|소모량"),
        DEFICIT("적자|결손|디피싯|deficit|(?:칼로리|열량|에너지).{0,6}(?:부족|초과|과잉|모자)"),
        PROTEIN("단백질|프로틴|protein"),
        TARGET("목표|달성|타[겟깃]|target|채[웠우]|충족"),
        BODY("체중|몸무게|체성분|인바디|골격근|근육량|체지방|bmi|몸변화|감량|살이?(?:빠|쪘|찐)"),
        GUIDE("(?:저장|수정|삭제|추가|등록|설정|편집|입력|공유)(?:이?안(?:돼|되|됨|눌)|되지않|실패|오류|할수있|가능한가)"
            + "|방법|사용법|이용법|절차|순서|메뉴|도움말|가이드|매뉴얼|설명서|기능"
            + "|(?:하|보|쓰|잡|남기|보내|바꾸|고치|지우|만드|끊)는법"
            + "|어디(?:서|에서|로)(?:해|하|봐|보|확인|볼|눌|들어|설정|신청|등록)"
            + "|어떻게(?:해|하나|하면|하는|하죠|하지|써|쓰|사용|등록|예약|취소|보내|보나|봐|볼|잡|남기|확인|바꾸|바꿔|변경|설정"
            + "|추가|신청|승인|초대|연결|기록|공유|삭제|해제|지우|지워)");

        private final Pattern pattern;

        Concept(String pattern) {
            this.pattern = Pattern.compile(pattern);
        }
    }

    /** TRAINER 는 "내 일정"처럼 트레이너 자신을 말한 경우다. */
    enum Who { ONE, EVERYONE, TRAINER, UNSAID }

    /** 정해진 문구만 내보낸다. 받은 말을 되풀이하지 않는다. */
    enum Block {
        CHANGE("저는 조회만 할 수 있어요. 예약이나 기록을 바꾸는 일은 해당 화면에서 직접 해 주세요.", Topic.GUIDE),
        PERIOD("오늘, 이번 주, 다음 주, 이번 달, 지난달, 최근 2주, 최근 3개월 가운데 하나로 물어봐 주세요."
            + " PT 일정은 '다음 주 월요일 PT 일정'처럼 이번 주나 다음 주의 하루도 물어볼 수 있어요."),
        LIFT("종목별 변화는 지금 벤치프레스만 확인할 수 있어요.", Topic.BENCH_TREND, Topic.PLATEAU),
        SUBJECT("무엇의 변화인지 알려 주세요. 벤치프레스나 체중이라고 말해 주시면 확인할 수 있어요.",
            Topic.BENCH_TREND, Topic.PLATEAU, Topic.BODY_TREND),
        COMPARE("회원끼리 비교하는 질문은 PT 출석률이 가장 낮은 회원과 중량이 정체된 회원만 전체에서 찾을 수 있어요."
            + " 이름이나 다른 조건 없이 하나씩 물어봐 주세요.", Ranking.LOW_ATTENDANCE, Ranking.ROSTER_PLATEAU);

        final String message;
        final List<Subject> alternatives;

        Block(String message, Subject... alternatives) {
            this.message = message;
            this.alternatives = List.of(alternatives);
        }
    }

    /** 아래 둘은 "없는 회원"처럼 여러 회원을 찾을 때만 쓴다. "오늘 수업 없어?"는 일정을 묻는 말이다. */
    private static final Pattern UNBOOKED_LOOSE = Pattern.compile(
        "(?:예약|일정|스케[줄쥴]|pt|피티|수업)[이가을를도은는]?(?:아직|전혀|하나도)?[없비]");
    private static final Pattern INACTIVE_LOOSE = Pattern.compile(
        "(?:운동|활동|기록|접속|출석)[이을를은도가]?(?:아예|전혀|거의|한번도)?[안못없쉬쉰]");
    private static final Pattern COUNT = Pattern.compile("횟수|회차|몇[번회]");
    private static final Pattern PT_DONE = Pattern.compile("몇[번회](?:이나|정도)?(?:했|왔|나왔|받|진행|빠)");
    /** 무엇을 먹었는지만 물은 말. 단백질이나 적자라고 하지 않았으면 둘 다 후보다. */
    private static final Pattern DIET = Pattern.compile("식단|식사|영양|섭취");
    private static final Pattern STRENGTH =
        Pattern.compile("기록|중량|무게|얼마|최고|1rm|(?<![a-z])pr(?![a-z])|몇키로|kg");
    private static final Pattern VOLUME = Pattern.compile("볼륨|volume");
    /** 벤치프레스가 아닌 종목과 부위. 이것을 물었는데 벤치프레스나 전체 운동으로 답하지 않는다. */
    private static final Pattern OTHER_LIFT = Pattern.compile("스쿼트|데드|오버헤드|밀리터리|숄더프레스|레그|런지|풀업|턱걸이"
        + "|딥스|랫풀|바벨로우|덤벨로우|이두|삼두|하체|어깨|등운동|squat|deadlift|(?<![a-z])ohp(?![a-z])");
    private static final Pattern WORKOUT_DAYS = Pattern.compile("운동[을를]?(?:한|했던)?(?:날|며칠|몇일|몇번|일수|횟수)");
    private static final Pattern WORKOUT_DONE =
        Pattern.compile("날|며칠|몇[일번회]|횟수|빈도|언제|했|하고|기록|일수|자주|얼마나|꾸준");
    private static final Pattern NEXT_PT = Pattern.compile("언제|다음(?:pt|피티|수업|예약|일정|레슨)");

    private static final Pattern ONE = Pattern.compile("[이그]회원(?!들)|이분(?![명석류기할량야포당위])|이사람|해당회원|선택[한된]회원|얘(?!기)");
    /**
     * 회원을 꾸미는 말이 앞에 있으면 여러 회원 가운데 찾는 것이다. "○○ 회원 운동 안 했어"는 한 사람 이야기다.
     * "2주 동안"의 안은 부정이 아니지만 붙여 읽은 "운동 안 한"의 안은 부정이다.
     */
    private static final Pattern EVERYONE = Pattern.compile("누구|누가|회원들|(?:전체|모든|어떤|우리)회원"
        + "|회원(?:전체|모두|목록|명단|중)|명단|몇명|미예약|미배정|(?<![저나주달])는(?:회원(?!님)|사람)"
        + "|(?:(?<!(?<![운활])동)안(?!녕)|[못없뜸쉬쉰])[가-힣]{0,4}(?:회원|고객|사람|수강생|분들)");
    private static final Pattern TRAINER =
        Pattern.compile("(?<!안)내(?:일정|스케[줄쥴]|수업|예약|pt|캘린더)|(?<!하)나의|저의|(?<![언어])제(?:일정|스케[줄쥴]|수업|예약)");
    /** 이름을 부른 질문. 이름은 꺼내지 않는다. 고른 회원 기준이라고 답에 밝히는 데만 쓴다. */
    private static final Pattern NAMED = Pattern.compile("(?<![가-힣])"
        + "(?!회원|고객|선생|코치|트레이|관장|우리|해당|선택|모든|전체|어떤|이번|오늘|최근|지난|다음|신규|기존|담당|여자|남자|남은"
        + "|[월화수목금토일](?:요일|욜))"
        // 회원을 꾸미는 말은 이름이 아니다. 이름으로도 쓰는 말("채운", "하루")은 여기에 넣지 않는다.
        + "(?!(?:가장|제일|젤|안|못|잘|많이)?(?:낮은|높은|적은|많은|좋은|나쁜|빠진|떨어진|늘어난|줄어든|나온|쉬운|멈춘|넘은|다른"
        + "|잡은|받은|먹은|찍은|맡은|끊은|오른|올린|내린|줄인|늘린|끝난|남긴|넘긴|밀린|보낸"
        + "|미예약|무예약|미배정|미운동|미출석|미참여|미방문|노쇼|결석|불참|출석|참석|예약|정체|부진|피티|레슨|수업|운동|헬스"
        + "|그럼|그러면|그리고|근데|그런데|혹시|전부|모두|내일|어제|모레|금주) ?회원)"
        + "[가-힣]{1,3}[가-힣&&[^는한된힌던]] ?(?:회원님?|님|씨)(?!들)");

    /** 답할 수 없는 기간. 조용히 가까운 기간으로 바꾸지 않는다. 답할 수 있는 기간을 지운 나머지에서 찾는다. */
    private static final Pattern OTHER_PERIOD = Pattern.compile("어제|그제|그저께|내일(?!정)|모레|지난주|저번주|다다음주|다음달"
        + "|지지난[주달]|저저번[주달]|작년|올해|내년|지난해|상반기|하반기|분기|(?:최근|지난|요)한달|한달(?:간|동안|치|사이)"
        + "|일주일(?!에)|\\d+(?:년|월|일|주|개월|달)");
    /** 하루나 주의 일부를 말한 것. 하루로 정하지 못하면 한 주나 한 달로 넓혀 답하지 않고 되묻는다. */
    private static final Pattern WEEKDAY = Pattern.compile("[월화수목금토일](?:요일|욜)|주말(?![해씀])|주평일|주초(?![대과])|주[초중후]반"
        + "|주의?(?:첫|마지막)날|(?:mon|tues|wednes|thurs|fri|satur|sun)day|weekend");
    /** "다음 주 월", "이번 주 월수금"처럼 줄인 요일. 붙여 읽으면 "일정"의 일과 구분할 수 없어 띄어쓰기가 있는 글에서 찾는다. */
    private static final Pattern SHORT_DAYS = Pattern.compile("(?:이번 ?주|금주|다음 ?주|담주)(?: ?의)? ?[월화수목금토일]"
        + "(?:[ ,·/~-]*[월화수목금토일])*(?=$|[^가-힣]|은|는|에|도|만|이랑|하고|부터|까지)");
    private static final Pattern DAY_NAME = Pattern.compile("([월화수목금토일])(?:요일|욜)");
    private static final Pattern WEEK = Pattern.compile(Period.THIS_WEEK.pattern + "|" + Period.NEXT_WEEK.pattern);
    private static final Pattern DAY_OF_WEEK = Pattern.compile("(?:" + WEEK + ")의?" + DAY_NAME);

    private static final String PLEASE = "(?:줘|주세요|줄래|줄수|주실|달라|주라)";
    private static final Pattern CHANGE = Pattern.compile("(?:예약|등록|취소|삭제|변경|수정|차감|추가|승인|거절|해제|발급|제안"
        + "|입력|기록|처리|연장|공유|전송|발송|저장|초대|신청)[을를]?좀?(?:해|시켜)(?:" + PLEASE + "|라?$)"
        + "|(?:잡아|옮겨|바꿔|지워|고쳐|보내|넣어|깎아|만들어|짜|끊어|남겨|미뤄)" + PLEASE);

    /** 짧게 이어 묻는 말. 기간을 말하지 않았으면 앞 답의 기간을 따른다. */
    private static final Pattern FOLLOW_UP = Pattern.compile("(?:그럼|그러면|그리고|그때).*|.{1,10}[은는도]요?");
    /** 앞 질문을 잇는 말. 이것과 기간을 빼고도 남는 말이 있으면 새 질문이므로 앞 주제로 답하지 않는다. */
    private static final Pattern CONNECTIVE = Pattern.compile("그렇다면|그러면|그럼|그리고|혹시|그건|이회원|이분|기준|기간|동안"
        + "|최근|지난|어때요?|어땠어요?|(?:알려|보여)(?:줘요?|주세요)|궁금해요?|다시|좀|으로|[은는이가도요엔로에간치]");

    // ---------------------------------------------------------------- 아는 말로만 이루어진 질문
    // 회원 비교와 하루 일정은 남는 말이 없을 때만 답한다. 이름, 다른 조건, 겹친 질문을 모르는 채 지나치지 않기 위해서다.

    /** 낱말 뒤의 조사와 어미. 붙여 읽으므로 다음 낱말의 첫 글자("가장", "이름", "중량", "요즘", "지금")는 남긴다. */
    private static final String TAIL = "(?:(?:중(?!량)|가운데)(?:에서|에|서)?)?(?:이야|이에요|이예요|예요|에요|야|인가요?|인지"
        + "|(?:이었|였)(?:어요?|나요?|니|지|는지)|이지(?!금)|이[죠니]|일까요?|입니까|에서|에는|에도|에|엔|은|는|이(?!름)|가(?!장|르|진)|을|를|의|도|만|으로|로)?(?:요(?!즘))?";
    /** 기간이나 요일을 지운 자리(공백)에 남은 말. "이 회원"의 이가 지워지지 않도록 이는 넣지 않는다. */
    private static final String AFTER_PERIOD = "(?<= )(?:간|동안|기준|기간|치|날)+" + TAIL
        + "|(?<= )(?:중(?!량)에?|에서|에는|에도|에|엔|은|는|의|도|만|으로|로)요?";
    private static final String PEOPLE = "(?:(?:회원|사람|고객|수강생)(?:님|분)?들?|(?<=[은한된는인춘])분들?)";
    private static final String WHO = "(?:(?:누구(?:누구)?|누군|몇명)(?:지(?!금)|죠|니|데|이나)?|누가)";
    private static final String COMMON = PEOPLE + TAIL + "|" + WHO + TAIL + "|(?:이름|목록|명단|리스트)" + TAIL
        + "|우리|전체|모든|(?:어떤|담당|나의|저의|내|제)(?=회원|사람|고객|수강생)"
        + "|있(?:었(?:어요?|나요?|니|는지|던)|어요?|나요?|니|는지|을까요?|습니까|지|는)?"
        + "|(?:알려|찾아|보여|골라|뽑아|추려|말해|가르쳐|확인해|조회해|정리해)"
        + "(?:주(?:세요|실래요?|실수있나요?|라|십시오)|줘요?|줄래요?|줄수있(?:어요?|나요?|니)|봐(?:주세요|줘요?|요)?)?"
        + "|(?:확인|조회|부탁)(?:해요?|드려요|드립니다|합니다)?|궁금(?:해요?|합니다)?"
        + "|그렇다면|그러면|그럼|그리고|그건|혹시|다시|좀|총|지금|현재|" + AFTER_PERIOD;
    private static final String HOW = "|어때요?|어땠(?:어요?|나요?)|어떤가요?";
    private static final String RECENTLY = "|최근(?:에|들어)?|요즘|지난(?= )";
    /** "정체 없는 회원"은 반대말이라 알지 못하는 말로 남긴다. 사람 뒤에서 묻는 "없어?"만 안다. */
    private static final String NOBODY = "|(?<=[원람객생분들이은])없(?:어요?|나요?|니|는지)";

    private static final String ATTENDED = "(?:출석|참석|출결)[률율]?";
    private static final String MOST = "(?:가장(?!최근)|제일|젤)";
    private static final String LOW = "(?:낮(?:게나온|은지(?!금)|은가요|은|아요?|나요?|습니까|지|니)|저조(?:한|해요?|하지|하니|하나요?)"
        + "|안좋(?:은|아요?)|나쁜|떨어지(?:는|지|나요?))";
    private static final String LOWEST = "(?:최저|꼴찌|꼴등|최하위)";
    private static final String LIFTED = "(?:운동|웨이트|훈련|리프팅)?(?:중량|무게|근력|스트렝스|1rm)(?:운동|훈련)?";
    private static final String STALLED = "(?:정체(?:기|상태|구간)?(?:에(?:있는|빠진|들어간|접어든)|[가이]?(?:온|있는)"
        + "|를?겪(?:는|고있는|은)|되(?:는|고있는|어있는|었(?:어요?|나요?))|돼있는|된|됐(?:어요?|나요?|는지|니)|중인|인|한|야|예요|에요)?"
        + "|(?:플래토|plateau)(?:에빠진|상태인|인|가온)?|제자리(?:걸음)?(?:중인|인|하는)?|멈춘|멈췄(?:어요?|나요?)"
        + "|그대로(?:인|야|예요)?|안(?:늘고있는|늘어나는|늘어난|늘어요?|느는|오르는|오른)"
        + "|(?:늘|늘어나|오르)지(?:를|가|는|도)?(?:않(?:는|은|고있는|아요?)|못(?:하는|한)))";

    private static final Pattern LOW_ATTENDANCE_ONLY = Pattern.compile(COMMON + RECENTLY + NOBODY + "|가진"
        + "|(?:pt|피티|수업|레슨)(?:의|에)?(?=출석|참석|출결|회원|고객|수강생)|" + ATTENDED + TAIL + "|" + MOST + "|" + LOW
        + "|" + LOWEST + TAIL);
    private static final Pattern PLATEAU_ONLY =
        Pattern.compile(COMMON + RECENTLY + NOBODY + "|" + LIFTED + TAIL + "|" + STALLED);
    /** 비교한 답에 이어 기간만 바꿔 묻는 말. */
    private static final Pattern AGAIN_ONLY = Pattern.compile(COMMON + RECENTLY + HOW);
    private static final Pattern DAY_ONLY = Pattern.compile("(?:pt|피티|퍼스널(?:트레이닝)?|레슨|수업|세션|일정|스케[줄쥴]|예약|캘린더"
        + "|시간표|시간|약속|예정)(?:된|돼있는|되어있는|인)?" + TAIL
        + "|나의|저의|(?:내|제)(?=pt|피티|레슨|수업|세션|일정|스케|예약|캘린더|시간표)"
        + "|(?:몇(?:시|개|건|타임)(?:이나|나|부터)?|언제(?:지(?!금)|죠|니)?)" + TAIL
        + "|없(?:었(?:어요?|나요?|니|는지)|어요?|나요?|니|는지|습니까|지)?"
        + "|안?잡(?:혔(?:어요?|나요?|니|는지)|혀있(?:어요?|나요?|는지|는)|힌(?:거|게|것)?)" + TAIL
        + "|어떻게(?:돼요?|되(?:나요?|니|는지|지))|" + COMMON + HOW);

    private static final Pattern IS_ATTENDED = Pattern.compile(ATTENDED);
    private static final Pattern IS_LOWEST = Pattern.compile(LOWEST + "|" + MOST + ".*" + LOW);
    private static final Pattern IS_LIFTED = Pattern.compile(LIFTED);
    private static final Pattern IS_STALLED = Pattern.compile(STALLED);
    private static final Pattern IS_PEOPLE = Pattern.compile(PEOPLE + "|" + WHO);
    private static final Pattern IS_VAGUE = Pattern.compile("어때|어떤|어땠");

    /** 출석을 견주어 회원을 찾는 말. 답할 수 없는 비교여도 고른 회원 한 명의 출석으로 답하지 않는다. */
    private static final Pattern RANKED_PEOPLE = Pattern.compile("(?:(?:낮|높|저조|나쁜|좋은|적은|많은|최저|최고|꼴찌|꼴등|최하위|최상위)"
        + "[가-힣]{0,2}|" + MOST + "[가-힣]{0,12}[은는한된인던온])(?:회원|사람|고객|수강생|분(?![석류기]))");
    private static final Pattern EXTREME = Pattern.compile("가장|제일|젤|최저|최고|최하위|최상위|꼴찌|꼴등|낮|높|저조");
    /** 정체된 회원을 찾는 말. "정체되지 않은 회원"도 회원을 찾는 말이다. */
    private static final Pattern STALLED_PEOPLE = Pattern.compile(STALLED
        + "(?:[가-힣]{0,6}?[은는한된인던린])?(?:회원|사람|고객|수강생|분(?![석류기]))");

    /** last 와 lastPeriod 는 앞 답의 context 를 확인한 값이다. 이어 묻는 말이 아니면 쓰지 않는다. */
    static CoachIntent read(String question, boolean selected, Subject last, When lastPeriod) {
        question = CoachFollowUpLanguage.normalize(question, last, lastPeriod);
        question = CoachLessonLanguage.normalize(question);
        question = CoachRecordLanguage.normalize(question);
        String text = Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("\\s+", " ");
        String compact = compact(text);

        boolean named = NAMED.matcher(text).find();
        Who who = ONE.matcher(compact).find() ? Who.ONE
            : EVERYONE.matcher(compact).find() ? Who.EVERYONE
            : named ? Who.ONE
            : TRAINER.matcher(compact).find() ? Who.TRAINER : Who.UNSAID;
        Set<Concept> concepts = EnumSet.noneOf(Concept.class);
        for (Concept concept : Concept.values()) {
            if (concept.pattern.matcher(compact).find()) concepts.add(concept);
        }
        if (DIET.matcher(compact).find() && !concepts.contains(Concept.PROTEIN)) concepts.add(Concept.ENERGY);
        if (who == Who.EVERYONE && UNBOOKED_LOOSE.matcher(compact).find()) concepts.add(Concept.UNBOOKED);
        if (who == Who.EVERYONE && INACTIVE_LOOSE.matcher(compact).find()) concepts.add(Concept.INACTIVE);

        Set<Period> said = EnumSet.noneOf(Period.class);
        String rest = compact.replaceAll("오늘(?:까지|기준)", " ");
        for (Period each : Period.values()) {
            if (!each.pattern.matcher(rest).find()) continue;
            said.add(each);
            rest = each.pattern.matcher(rest).replaceAll(" ");
        }
        boolean unclearPeriod = said.size() > 1 || OTHER_PERIOD.matcher(rest).find();
        boolean aboutDay = WEEKDAY.matcher(compact).find() || SHORT_DAYS.matcher(text).find();
        When period = said.size() == 1 ? said.iterator().next() : null;
        rest = OTHER_PERIOD.matcher(DAY_NAME.matcher(rest).replaceAll(" ")).replaceAll(" ");

        Reading reading = classify(concepts, compact, who, selected);
        boolean continues = last instanceof Ranking || last instanceof Topic topic && topic.scope != Scope.NONE;
        boolean bare = continues && concepts.isEmpty() && reading.block() == null && !compact.isEmpty()
            && CONNECTIVE.matcher(rest).replaceAll("").isBlank();
        if (period == null && (bare || continues && FOLLOW_UP.matcher(compact).matches())) period = lastPeriod;

        Ranking ranking = null;
        boolean compares = !concepts.contains(Concept.GUIDE) && comparesMembers(compact, who, concepts);
        boolean aboutRanking = compares || bare && last instanceof Ranking;
        if (aboutRanking) {
            // 한 회원을 가리키는 말이 섞였으면 전체를 비교해 답하지 않는다.
            if (!pointsAtOne(text)) {
                ranking = compares ? ranking(rest) : only(AGAIN_ONLY, rest) ? (Ranking) last : null;
            }
            reading = new Reading(List.of(), true, ranking == null ? Block.COMPARE : null);
            who = Who.EVERYONE;
            named = false;
        } else if (bare) {
            reading = new Reading(List.of((Topic) last), true, null);
        }
        // 비교의 기간은 비교끼리만 이어진다. 일정에서 말한 날로 비교하거나, 비교한 기간으로 다른 것을 답하지 않는다.
        if (said.isEmpty() && aboutRanking != (last instanceof Ranking)) period = null;

        if (aboutDay || period instanceof Day) {
            boolean clear = only(DAY_ONLY, withoutDayAndPerson(text));
            // "다음 주 월요일 PT 알려줘"는 그날의 일정이다. "PT 회원"이라고 하면 고른 회원인지 전체인지 알 수 없다.
            if (aboutDay && clear && concepts.equals(Set.of(Concept.PT)) && !IS_VAGUE.matcher(compact).find()
                && !(who == Who.UNSAID && compact.contains("회원"))) {
                reading = new Reading(List.of(Topic.AGENDA), true, null);
            }
            boolean agenda = reading.certain() && reading.topics().equals(List.of(Topic.AGENDA));
            if (aboutDay) {
                // 요일만 말했으면 앞의 일정에서 말한 주만 이어받는다. 다른 주제의 기간으로 날짜를 만들지 않는다.
                boolean knownWeek = !said.isEmpty() || last == Topic.AGENDA;
                period = agenda && clear && knownWeek ? day(compact, period, !said.isEmpty()) : null;
                unclearPeriod |= period == null;
            } else if (!agenda || NEXT_PT.matcher(compact).find()) {
                period = null;
            } else {
                unclearPeriod |= !clear;
            }
        }

        List<Topic> topics = reading.topics();
        Block block = reading.block();
        if (!concepts.contains(Concept.GUIDE)) {
            if (CHANGE.matcher(compact).find()) block = Block.CHANGE;
            else if (block == null && unclearPeriod && (ranking != null || !topics.isEmpty())) block = Block.PERIOD;
        }
        // 이어받은 다음 주는 지난 기록을 묻는 주제에 쓰지 않는다. 직접 말한 다음 주는 남겨서 답할 수 없다고 알린다.
        if (period == Period.NEXT_WEEK && said.isEmpty() && !topics.stream().allMatch(Topic::future)) period = null;
        if (period == null && topics.equals(List.of(Topic.AGENDA)) && NEXT_PT.matcher(compact).find()) {
            period = Period.THIS_WEEK;
        }
        return new CoachIntent(topics, reading.certain(), concepts, period, who, named, block, ranking);
    }

    /** 이름을 부른 말이 있는지. 회원을 비교하는 질문은 named 를 지우므로 모델에 보내기 전에 따로 본다. */
    static boolean addresses(String question) {
        return NAMED.matcher(Normalizer.normalize(question, Normalizer.Form.NFKC).replaceAll("\\s+", " ")).find();
    }

    /** 기간을 말하지 않았으면 주제마다 정한 기본값. */
    When periodFor(Subject subject) {
        return period == null || subject instanceof Topic topic && topic.scope == Scope.NONE ? subject.usual() : period;
    }

    /** 되물을 때 권할 수 있는 주제. */
    List<? extends Subject> subjects() {
        return ranking == null ? topics : List.of(ranking);
    }

    /** 띄어쓰기와 문장부호, 보이지 않는 글자가 달라도 같은 말로 본다. */
    private static String compact(String text) {
        return text.replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    /** 아는 말을 지우면 남는 것이 없는지. */
    private static boolean only(Pattern known, String text) {
        return known.matcher(text).replaceAll("").isBlank();
    }

    /** "출석률이 회원 중"의 이는 조사다. "출석률 이 회원"의 이는 고른 회원을 가리킨다. */
    private static boolean pointsAtOne(String text) {
        return ONE.matcher(compact(text.replaceAll("(?<=[가-힣])이 (?=회원)", "가 "))).find();
    }

    private static boolean comparesMembers(String text, Who who, Set<Concept> has) {
        boolean everyone = who == Who.EVERYONE;
        return has.contains(Concept.ATTENDANCE)
            && (RANKED_PEOPLE.matcher(text).find() || everyone && EXTREME.matcher(text).find())
            || STALLED_PEOPLE.matcher(text).find() || everyone && has.contains(Concept.PLATEAU);
    }

    /** 회원 전체에서 찾을 수 있는 비교 하나만 물었을 때 그 주제. text 는 기간을 지운 질문이다. */
    private static Ranking ranking(String text) {
        if (!IS_PEOPLE.matcher(text).find()) return null;
        if (IS_ATTENDED.matcher(text).find() && IS_LOWEST.matcher(text).find() && only(LOW_ATTENDANCE_ONLY, text)) {
            return Ranking.LOW_ATTENDANCE;
        }
        return IS_LIFTED.matcher(text).find() && IS_STALLED.matcher(text).find() && only(PLATEAU_ONLY, text)
            ? Ranking.ROSTER_PLATEAU : null;
    }

    /** 누구인지는 이미 읽었으므로 "김하나 회원"처럼 알아본 이름은 지운다. 이름만 부른 말은 알아보지 못해 남는다. */
    private static String withoutDayAndPerson(String text) {
        String rest = ONE.matcher(compact(NAMED.matcher(text).replaceAll(" 회원"))).replaceAll("회원");
        return DAY_NAME.matcher(WEEK.matcher(rest).replaceAll(" ")).replaceAll(" ");
    }

    /** 요일 하나와 그 주를 모두 알 때만 하루다. 질문에 주가 없으면 period 는 이어 묻는 말일 때만 있는 앞 답의 기간이다. */
    private static Day day(String text, When period, boolean said) {
        Set<String> names = DAY_NAME.matcher(text).results().map(name -> name.group(1)).collect(Collectors.toSet());
        When week = period instanceof Day last ? last.week() : period;
        if (names.size() != 1 || week != Period.THIS_WEEK && week != Period.NEXT_WEEK) return null;
        return said && !DAY_OF_WEEK.matcher(text).find() ? null : Day.of(week, names.iterator().next());
    }

    private record Reading(List<Topic> topics, boolean certain, Block block) {
    }

    private static Reading classify(Set<Concept> has, String text, Who who, boolean selected) {
        if (has.contains(Concept.GUIDE)) return new Reading(List.of(Topic.GUIDE), true, null);
        boolean bench = has.contains(Concept.BENCH);
        if (!bench && OTHER_LIFT.matcher(text).find()) return new Reading(List.of(), false, Block.LIFT);
        boolean lift = bench || VOLUME.matcher(text).find();

        // 누구인지 말하지 않았으면 고른 회원이 있을 때는 그 회원, 없을 때는 전체 회원 이야기로 본다.
        boolean roster = who == Who.EVERYONE || who != Who.ONE && !selected;
        boolean inactive = has.contains(Concept.INACTIVE);
        Set<Topic> sure = EnumSet.noneOf(Topic.class);
        Set<Topic> maybe = EnumSet.noneOf(Topic.class);
        if (inactive) sure.add(roster ? Topic.INACTIVE : Topic.WORKOUT_DATES);
        if (has.contains(Concept.UNBOOKED)) {
            sure.add(roster ? Topic.PT_UNSCHEDULED : Topic.AGENDA);
        } else {
            boolean counted = has.contains(Concept.PT) || COUNT.matcher(text).find();
            boolean food = has.contains(Concept.PROTEIN) || has.contains(Concept.ENERGY);
            if (has.contains(Concept.REMAINING) && counted && !food) sure.add(Topic.PT_BALANCE);
            if (has.contains(Concept.SCHEDULE)) sure.add(Topic.AGENDA);
        }
        if (has.contains(Concept.ATTENDANCE) && !inactive
            || has.contains(Concept.PT) && PT_DONE.matcher(text).find()) sure.add(Topic.ATTENDANCE);
        if (WORKOUT_DAYS.matcher(text).find() && !inactive) sure.add(Topic.WORKOUT_DATES);
        if (has.contains(Concept.PROTEIN)) sure.add(Topic.PROTEIN_GOAL);
        if (has.contains(Concept.BODY)) sure.add(Topic.BODY_TREND);
        if (has.contains(Concept.DEFICIT)) {
            sure.add(Topic.CALORIE_DEFICIT);
        } else if (has.contains(Concept.ENERGY)) {
            maybe.add(Topic.CALORIE_DEFICIT);
            if (DIET.matcher(text).find()) maybe.add(Topic.PROTEIN_GOAL);
        }
        if (lift) {
            if (has.contains(Concept.PLATEAU)) sure.add(Topic.PLATEAU);
            else if (has.contains(Concept.TREND) || STRENGTH.matcher(text).find()) sure.add(Topic.BENCH_TREND);
            else maybe.addAll(List.of(Topic.BENCH_TREND, Topic.PLATEAU));
        }
        if (sure.size() == 1 && maybe.isEmpty()) return new Reading(List.copyOf(sure), true, null);
        maybe.addAll(sure);
        if (!maybe.isEmpty()) return new Reading(List.copyOf(maybe), false, null);

        // 정체나 성장은 벤치프레스나 볼륨이라고 말했을 때만 그 뜻으로 본다. 모델에도 고르게 하지 않는다.
        if (has.contains(Concept.PLATEAU) || has.contains(Concept.TREND)) {
            return new Reading(List.of(), false, Block.SUBJECT);
        }
        if (has.contains(Concept.WORKOUT) && !has.contains(Concept.PT) && WORKOUT_DONE.matcher(text).find()) {
            return new Reading(List.of(Topic.WORKOUT_DATES), true, null);
        }
        if (has.contains(Concept.PT)) {
            maybe.addAll(List.of(Topic.PT_BALANCE, Topic.PT_UNSCHEDULED, Topic.AGENDA, Topic.ATTENDANCE));
        }
        if (has.contains(Concept.WORKOUT)) {
            maybe.addAll(List.of(Topic.INACTIVE, Topic.ATTENDANCE, Topic.WORKOUT_DATES));
        }
        if (who == Who.ONE) maybe.removeIf(topic -> topic.scope == Scope.ROSTER);
        return new Reading(List.copyOf(maybe), false, null);
    }

    /** 받은 값은 오류에 넣지 않는다. 자유 입력이 응답이나 로그에 남지 않게 한다. */
    private static <E extends Enum<E>> E exact(E[] values, String value) {
        return Arrays.stream(values).filter(each -> each.name().equals(value)).findFirst()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT_VALUE));
    }
}
