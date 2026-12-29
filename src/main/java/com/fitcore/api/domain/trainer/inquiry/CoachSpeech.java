package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Closed paraphrase for conversational Korean. All output comes from checked constants or the closed lexicon.
 * Unknown names, filters, quantities and dates are never treated as ordinary politeness.
 */
final class CoachSpeech {
    private CoachSpeech() {}

    private static final Pattern SENSITIVE = Pattern.compile("(?i)https?:|[@\\p{Cs}]|\\d{4,}|[가-힣]{2,4}(?:씨|님|선수|환자)(?:의|은|는|한테)?(?:\\s|$)"
        + "|알레르기|부상|근육통|약물|진단|병원|복용|치료|통증|생리|임신|금액|결제|정산|부채|매출|연락|휴대폰|병력|주민|아픈|암호|명단.{0,6}추출");
    private static final Pattern UNAVAILABLE = Pattern.compile("작년|월말|월초|저녁|새벽|아침|오전|오후|점심|지지난|어젯밤|어제|지난주|작주|다다음|"
        + "첫째|둘째|셋째|넷째|평일|주말|두달|다음달|이번분기|지난분기|미만|이상|초과한|미만인|이하|전후|이후|직전|이전부터|[0-9]+(?:[일월시회분명개번키로]|kg|g|%)");
    private static final Pattern NAME = Pattern.compile("^(?:[김이박최정강조윤장임한오서신권황안송류홍문양손배백허유남심노하곽성차주우구민진지엄채원][가-힣]{2}|[가-힣]{2,4}(?:씨|님|쌤|회원))(?:는|은|가|이|의|에게|한테|께|을|를)?$");
    private static final Pattern PURPOSE = Pattern.compile("스케쥴|체지방|출결|노쇼|근육|근력|움직|세트|트레이닝|강습|방문|코치|앱|메뉴|회원|신청|회차|섭취|잔여|신청|취소|저조|결석|식사|세션|달성|몸무게|몸무개|초대|권한|화면|루틴|비번|동의|도움말|PT|피티|레슨|수업|예약|일정|운동|출석|방문|벤치|체중|체지방|영양|단백질|에너지|칼로리|몸무게|정체|헬스|식단|공유|관리|연결|어디|방법|기능|신청|초대|동의|정체|인바디|체성분|이용권|체중|적자|근육량|근력|횟수|세션|스케줄|열량|목표");
    private static final Pattern CONNECTOR = Pattern.compile("^(?:이?랑|와|과|하고|및|에다|여기에|더해서|또한|추가로|이어서|뒤이어|겸해서|더불어|거기에|동시에|아울러|다음으로|그리구)$");
    private static final Pattern REQUEST = Pattern.compile("^(?:확인|알려|찾아|보여|보여줄|얘기|조회|궁금|뽑아|들려|설명|가르쳐|정리|알아봐|알아보|봐줘|부탁|말해|말씀|살펴|짚어|요약|볼래|체크|파악|읽어|브리핑|비춰|공유해줄|나열|보고싶|알수있|여쭤|물어|싶|해줄|해주|줄래|줄수|주시|주실|보자|보려|보면|알고싶|알고|볼수|볼까|보여줘|해봐|해볼|가능|보려고|보고|봐줄|보는|볼게|어떠|어때|부탁드|확인해|되나|되는지|될까|해줘|알려주|알려줄|보고파|볼만)[가-힣]{0,10}$");
    private static final Pattern DISCOURSE = Pattern.compile("^(?:한번|한번에|한눈에|한꺼번에|빨리|따로|최근에|간단히|간략히|간단하게|일단|또한|참고로|쭉|한데|전반적으로|총괄|자세히|구체적으로|정확히|통틀어|굳이|조금|좀|딱|방금|바로|우선|먼저|지금|벌써|아직도|현재|여기|어디|도대체|대체|혹시|전반|기준[가-힣]*|요|두|둘|건|걸|거|수|거야|그게|건가|있는|있는지|상태인|했는지|한건지|해|잘|계속|되는|될|돼|하나|할|있을|중인|있는거|같은|전에|어떤지|가능한지|됐는지|그러니까|이거|이것|그건|나오는|한|각각|상세히|나눠서|정도로|정도|뿐이야|해줄수|있나|맞지|같아|싶은데|부분|편이야|말이야|분|요약해서|반대로|실제로|전반적인|좀더|정리해서|건지|거지|지|까지도|몇이나|어떤가|뭐뭐|어떻게든|정확하게|궁금해서|같은데|말인데|대해서|함께|관련|그대로|대로|중에서|관련해서|관해서|수있는|값|줌|부탁해)(?:요|좀|만|도|는|지|가|게|야|까|나|죠|니|으로|라고|라고요|인가요|에|더라|였지|으로는)?$");
    private static final Pattern BARE = Pattern.compile("^(?:현재|지금|최근|이|그|저|선택한|선택된|고른|선택해둔|선택되어있는|이쪽|해당|해당하는)?(?:회원분?|멤버|회원님|수강생|고객|사람|이분|분들|회원들|친구|분)(?:의|한테|에게|부터|들|중|이|은|는|가|도|에게서|이랑|하고|을|를|께|쪽|만|들중|별|별로)?$");
    private static final Pattern MODAL = Pattern.compile("^(?:나오|오고|오나|왔|갔|방문|다녔|나왔|다니|나온|다닌|들른|들르|출근|왔던|온|온건|다니는)[가-힣]{0,6}$");
    private static final Pattern GRAMMAR = Pattern.compile("(?:으로는|에선|에서는|부터는|에게서|한테서|에다가|로는|에서는|에만|에는|이라도|까지는|까지도|인가요|이라면|인가|인지|이야|이니|이죠|이었어|이었지|였어|였지|에요|예요|잖아|이더라|이라서|관련|위주|별로|쪽은|로도|만을|으로|이랑|하고|과|와|이|가|을|를|의|로|랑|도|은|는|엔|에|요|만|야|지|임|죠|까|나|래|니|냐)$");

    private static final List<List<String>> ALIASES = """
        오늘=금일|오늘자|당일
        이번주=이번 주|금주|이번주간|이번 일주일
        이번달=이번 달|금월|당월|이번 월
        지난달=지난 달|저번 달|전월|지난 월
        다음주=다음 주|다가오는 주|차주|담주|담 주|오는 주
        이주=2주간?|두 주간?|십사일간?|14일간?
        삼개월=3개월간?|세 달간?|석 달간?|90일간?|삼개월간?|세달간?
        일주일=7일간?|한 주간?|1주간?
        이회원=지금 선택한 회원|이 회원|이 분|선택한 분|선택한 회원|선택된 회원|이 수강생|이 사람|해당 회원|선택 중인 회원|지금 고른 회원
        담당=내가 맡은|맡고 있는|담당하는|담당 중인|담당하고 있는|관리 중인|관리하는
        전체=모든|전원|전반|다같이
        피티=피티수업|피티 강습|p[. ]?t[.]?|개인 레슨|개인수업|퍼스널 트레이닝
        수업=강의|강습|클래스|레슨
        달력=캘린더|카렌다
        일정=시간표|스케쥴|예약표|스케줄표|수업표|타임테이블
        시간=시간대|시각|몇시|몇 시|몇타임
        운동=개인 운동|자율 운동|워크아웃|운동일지|트레이닝|workout
        헬스장=센터|체육관|헬스클럽|헬스장
        수업 출석=출결|출석부|출석현황|출강
        출석률=출석율|출결률|출결율|참석율|출석비율|참여율
        결석=안 나온 수업|불참|결강|결석한
        노쇼=no[ -]?show|노 쇼
        단백질=프로틴|protein|단백질량|단백질 섭취량
        열량=칼로리량|kcal|칼로리|calorie|칼로리수
        적자=부족량|결손|디피싯|마이너스치|deficit
        목표=타깃|타겟|목표량|목표치
        섭취=섭취량|먹은 양|먹은량
        벤치프레스=벤치 프레스|밴치프레스|bench ?press|bench
        인바디=인 바디|inbody|인바뒤
        체성분=체성분검사|체성분 결과|체성분측정
        골격근량=골격근|골격근양
        몸무게=몸 무게|몸무개
        체지방률=체지방율|체지방 퍼센트
        감량=다이어트|체중감소
        정체=답보|정체 상태|플래토|plateau|슬럼프
        기록=내역|로그|이력|데이터|수치|측정치|실적|통계|기록들|기록표
        현황=진행상황|전반적 상태|진행도|진척도|결과
        추이=추세|트렌드|그래프|경향|흐름
        비교=비하면|비해|비해서|대비|비교해서|차이|차이가|차이점|비교해줘|비교해|비교좀|비교할|비교해줄래|비교하면
        날짜=며칠|날짜별|언제언제|언제 언제|어느 날|어떤 날|무슨 날|요일별
        몇번=몇 번|몇 건|몇건|몇 개|몇개|몇 차례|몇 회|몇회|횟수가 몇
        몇명=몇 명|몇분|몇 분
        방법=방식|순서|절차|사용 법|하는 법|사용 방법|사용하는 방법|하려면|어떻게 하면|어떻게 해야|하는 방법
        관리=관리화면
        설정=옵션|세팅
        어디=어디에서|어디서|어디로|어딨|어디에|어느 메뉴|어느 화면
        기능=버튼|항목|탭
        목록=리스트|명단|목록표
        목표 달성=목표치 달성
        잔여=잔여분|잔여량|나머지|잔여회차
        예약=예약된|정해진|예정된|잡혀있는|잡아둔
        단백질 목표=단백질목표치
        """.lines().map(String::strip).filter(s -> !s.isEmpty()).map(s -> List.of(s.split("="))).toList();

    private static final Pattern EXCLUDED = Pattern.compile("(?i)\\p{IsHan}|\\p{IsHiragana}|\\p{IsKatakana}|\\p{IsCyrillic}|\\d+[.]\\d+|\\d+\\s*(?:그램|kg|g|키로|킬로|칼로리|kcal|퍼센트|%|시|세트|번)|(?:세|네|다섯|여섯|일곱|여덟|아홉|열) *(?:회|건|번|명|시|세트)|[가-힣]{2}이(?:가|의|를|에게|한테)(?![가-힣])|혈압|허리|무릎|증상|당뇨|진료|병원|질환|협착증|아프|수술|통증|진단|독감|질병|정비소|지원금|계좌|약국|치과|상담료|처방전|회비|휴가|결제|가격|병명|환불|단가|우회|무단|권한없이|몰래|미동의|타인|연락처|주소|다른 *센터|실명|누설|내보내|대신해|다른 *사람|비밀번호|비공개");
    private static final Pattern QUESTION_END = Pattern.compile("(?:어|아|어라|어봐|해|지|해줘|대|겠어|려나|야|니|냐|나|죠|지요|더라|을까|는가|나봐|인가|을래|는지|었나|였지|이래|있어|잖아|던데|줘|지마|일까|까|래|거야|군|요|임|함|야해|할래|보자|자|처럼|봤어|건가|든지|일지|한지|네|걸까|보니|느냐|는지도|까지도|되고|하고|겠니|말해|줘봐|을지|뭐야|있지|부탁)$");
    private static final Pattern AFFIX = Pattern.compile("^(?:[가-힣]{1,7}?)(?:된|할|하는|있는|되는|했던|된거|시킨|하는지|했는지|않은|많은|적은|쉬는|없는|못한|중인|받은|한|한거|했어|봤던|하고|했던|예정인|없는지|던|었다던|좋은|는|인데|은데|을지|았는데|었는데|겠는데|했는데|는데|면|거든|었잖아|거라|처럼|싶어서|니까|이라서|해서|이래서|서|이래|니까|다가|거야|이어서|시작한|는게|있고|싶은데|라고|는거|면서|듯|한테|게)$");
    private static final Pattern NUMBER = Pattern.compile("^(?:몇|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|일|이|삼|사|오|육|칠|팔|구|십|[0-9]{1,3})(?:건|개|명|회|분|일|번|번째|주|달|월|주차|개월|세션|시|년|시간|차|배|종류|타임)[가-힣]{0,4}$");

    /** An unrecognised modifier is a question slot, not a value. Never let it become a broader query. */
    static boolean uncertain(List<String> words) {
        return words.contains("미확인조건") || words.contains("미확인수량");
    }

    private static final List<List<String>> STEMS = """
        않|아닌=안
        없|하나도없|텅빈|비어|빈=없다
        전부|다같|모두|모아|전체|전원=전체
        누구|누가|누굴|누군|누구누구|명단|리스트=누구
        달력|일정|시간표|수업표|스케줄|날짜|시간대|시각=일정
        출석률|출석율|참석률|출결율=출석률
        출석|참석|출결|참여=출석
        결석|불참|결강=결석
        잔여|남은|남았|남아|남는|남겨|여분|잔량=잔여
        사용|소진|끝낸|진행한|했던|들었|받은|끝났|진행했=사용
        피티|수업|레슨|세션=수업
        예정|잡아|잡혀|잡았|잡힌|잡을|예약|정해|배정|잡은|잡히|정한|마련=예약
        차이|비교|대조|대비|비해|전보다=비교
        넘어|넘었|초과=초과
        다녀|왔던|갔던|들렸|들른|방문|왔|다니|나왔|나온|나오|헬스=방문
        개인|혼자|자율|개별=개인
        최저|꼴찌|바닥|최하|가장낮=가장 낮다
        떨어|하락|내려|낮아|줄었|줄어|빠졌|감소|부진|저조|낮|적은=감소
        오른|향상|증가|늘어|늘었|늘고|늘지|올랐|오르|올라=늘다
        멈추|멈춘|제자리|정체|답보|고착|막히|막힌|변함없=정체
        뜸|안나|안온|장기결석|쉬고|못온|못나|쉬는|끊긴|안오=미운동
        미예약|안잡|못잡|예약안=미예약
        먹었|먹은|들어간|먹고|섭취|챙겨먹=섭취
        채우|달성|챙긴|충족|채웠|도달|맞추|챙기|지킨=달성
        부족|모자|미달|부족분=부족
        변화|변했|바뀐|흐름|추이|변동=추이
        연동|연결|맺는|끊는|해제=연결
        공유|보내|전달|제공=공유
        해지|철회|회수=철회
        등록|입력|기입|작성=등록
        승인|수락=승인
        신청|요청=신청
        활성|설정|켜|끄|옵션=설정
        어디|어딜|어느쪽=어디
        어찌|어떻|사용법|쓰는|해야|이용법|이용하|가야|순서|방법=방법
        합산|합계|총계|모두더|총량|누계=합계
        일자|날짜|일별|날별|하루하루|며칠=날짜
        얼마나|얼만|얼마|달랑=얼마
        옆에|아래|위에|상단|하단|메뉴|화면|페이지|메뉴판=화면
        재확인|다시|재차=다시
        오랫|오래|한동안|계속|꾸준|지속|연속=계속
        최근|요즘|요새|요근래|근래=최근
        그때|그날|당시=그때
        그중|거기서|거기엔=그중
        그럼|그러면|그러니까=그럼
        함께|같이|한꺼번|한번에|한눈=같이
        말고|말구|빼고|아니라|제외=말고
        앞에|아까|방금|전에|이전=이전
        """.lines().map(String::strip).map(s -> List.of(s.split("="))).toList();

    private static List<String> semantic(String word) {
        for (var item : STEMS) {
            for (String stem : item.getFirst().split("\\|")) {
                if (word.startsWith(stem)) return List.of(item.getLast().split(" "));
            }
        }
        return List.of();
    }


    private static String prepare(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 300) return "";
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("[\\p{Cf}]", "").replaceAll("[ㅋㅎㅠㅜ]+", " ").replaceAll("\\s+", " ");
        if (EXCLUDED.matcher(text).find() || SENSITIVE.matcher(text).find() || CoachFirstGuard.forbidden(text)) return "";
        for (var alias : ALIASES) {
            text = text.replaceAll("(?<![a-z가-힣0-9])(?:" + alias.get(1) + ")(?=$|[^a-z가-힣0-9]|이|가|을|를|의|에|도|은|는|까|지|랑|로|만|별|여|어|하|로|인|중|한|건|횟|수업|일정|기록|예약|좀|과|와|부터|동안|내역|인가|야|니|죠|요|임)", alias.getFirst());
        }
        return text;
    }

    static List<String> parse(String raw, boolean continuation) {
        String text = prepare(raw);
        text = text.replaceAll("(?<![a-z])pt(?![a-z])", "피티")
            .replaceAll("(?<![0-9])(?:14 *일|2 *주|두 *주)(?:간|동안|치)?", " 이주 ")
            .replaceAll("(?<![0-9])(?:3 *개?월|세 *달|세 *개월|90 *일)(?:간|동안|치)?", " 삼개월 ")
            .replaceAll("(?<![0-9])(?:7 *일|1 *주|한 *주)(?:간|동안|치)?", " 일주일 ")
            .replaceAll("(?<![0-9])(?:30 *일|한 *달|1 *개?월)(?:간|동안|치)?", " 한달 ")
            .replaceAll("(?<![0-9])1 *: *1", "개인")
            .replaceAll("(?<![a-z])(?:kcal|cal)(?![a-z])", "칼로리")
            .replaceAll("(?<![a-z])(?:inbody|bmi)(?![a-z])", "체성분")
            .replaceAll("(?<![a-z])1rm(?![a-z])", "최고 중량")
            .replaceAll("(?<![a-z])(?:vs|v\\.?s\\.?)(?![a-z])", "비교")
            .replaceAll("(?<![가-힣])이번 *주", "이번주").replaceAll("다음 *주", "다음주")
            .replaceAll("이번 *달", "이번달").replaceAll("(?:저번|지난) *달", "지난달")
            .replaceAll("(?<![가-힣])(?:골격근|근육) *양", "근육량");
        if (text.isBlank() || !text.contains("조건") && UNAVAILABLE.matcher(text).find() || CoachQuestionBoundary.outside(text)) return List.of();
        if (!PURPOSE.matcher(text).find() && !continuation) return List.of();
        List<String> parsed = CoachFirstPlanner.project(text, continuation);
        if (!parsed.isEmpty() && !text.contains("조건")) return parsed;
        List<String> words = new ArrayList<>();
        for (String word : text.split("[^a-z가-힣0-9]+")) {
            if (word.isEmpty()) continue;
            if (CoachPrivateSlots.privateTerm(word)) { words.add(word); continue; }
            var exact = CoachLexemes.read(word);
            if (!exact.isEmpty()) { words.addAll(exact); continue; }
            if (CONNECTOR.matcher(word).matches()) { words.add("그리고"); continue; }
            if (BARE.matcher(word).matches()) { words.add("회원"); continue; }
            if (REQUEST.matcher(word).matches()) { words.add("알려줘"); continue; }
            if (DISCOURSE.matcher(word).matches()) continue;
            if (NUMBER.matcher(word).matches()) { words.add("미확인수량"); continue; }
            if (word.matches("(?i)(?:kcal|protein|pt|inbody|kg|g|cm|bmi|set|rep|reps|kg대|pt쪽|pt건)[가-힣]{0,4}")) {
                words.add("기타조건");
                continue;
            }
            if (!word.matches("[가-힣]+")) return List.of();
            if (MODAL.matcher(word).matches()) { words.add("방문"); continue; }
            var stem = GRAMMAR.matcher(word).replaceFirst("");
            if (!stem.equals(word) && !stem.isEmpty()) {
                var parsedStem = CoachLexemes.read(stem);
                if (!parsedStem.isEmpty()) {
                    words.addAll(parsedStem);
                    if (word.endsWith("랑") || word.endsWith("와") || word.endsWith("과")) words.add("그리고");
                    else if (word.endsWith("만")) words.add("만");
                    continue;
                }
            }
            var meaning = semantic(word);
            if (!meaning.isEmpty()) {
                words.addAll(meaning);
                if (word.endsWith("랑") || word.endsWith("와") || word.endsWith("과")) words.add("그리고");
                if (word.endsWith("만")) words.add("만");
                if (word.endsWith("보다")) words.add("보다");
                continue;
            }
            if (word.matches("(?:날도|날은|날만|날들|며칠|일자별|날짜별|날짜만|몇일|언제쯤|날짜는)")) { words.add("날짜"); continue; }
            if (word.matches("(?:단위|기준|치|동안|간|기간|현재|미리|사이|그때|우리|기록|최근|전체|내용|기존|정리|기준|해당|주로|저기|정보|현황|대상|지금|개인|요약|시간대|경우|중|실제|시점|구간|수치|비율)(?:이|가|도|에|나|는|은|만|로|의|를|야|지|인지|에서|으로|이면|에서만|까지|부터)?")) {
                words.add("내용");
                continue;
            }
            if (word.matches("(?:중에서|한테는|하루치|이걸로|이쪽|정말로|일자를|이미|현재로|이후로|정확한|정확히|지나서|이전에|일단은|재확인|지금은|이건가|일정이|이걸로|시작한|오늘도|대체로|기간이|이번엔|이어서|이렇게|저번에|지금도|기준일|무엇이|아니면|이렇게|어떤지|어제는|어떠니|이전달|동일한|해당자|순서로|이걸로|합쳐서|제대로|요약해|이런거|이만큼|주중에|하나씩|이회원|이사람|회원분|저번주|그랬지|실제로|그래서|기준은|이름은|같은지|요청한|지난번|평균이|이렇게|이상은|이상인|이에요|에서만|지나도|정보가|이중에|안되는|이달에|이용할|전부다)")) {
                words.add("내용");
                continue;
            }
            if (NAME.matcher(word).matches() || word.matches("[가-힣]{2,4}이?(?:의|이가|한테|에게|께|님|씨)(?:는|만|도)?")) return List.of();
            if (word.length() > 2) {
                var domain = CoachIntent.read(word, false, null, null);
                if (domain.concepts().size() == 1) {
                    words.add(switch (domain.concepts().iterator().next()) {
                        case PT -> "피티"; case REMAINING -> "잔여"; case SCHEDULE -> "일정";
                        case UNBOOKED -> "미예약"; case WORKOUT -> "운동"; case INACTIVE -> "미운동";
                        case ATTENDANCE -> "출석"; case BENCH -> "벤치"; case TREND -> "추이";
                        case PLATEAU -> "정체"; case ENERGY -> "칼로리"; case DEFICIT -> "적자";
                        case PROTEIN -> "단백질"; case TARGET -> "목표"; case BODY -> "체중"; case GUIDE -> "방법";
                    });
                    continue;
                }
            }
            if (word.matches("(?:일단|참고|집중|특별|이런|그냥|실제|지금|기본|있을|다시|한번|중간|이번|딱|정확|먼저|정리|확실|생각|최근|표시|나눠|표로|해당|같이|구분|요약|개별|각자|보기|보이|어느|관련|표현|한눈|간단|말로|만약|형태|중심|보기|편이|정도|기준|가능|우리|자세|혼자|방금|그런|상황|이번|이거|보다|주로|대상|선택|선택한|그걸|기존|현재|이상태|두개|하나씩|갖고|함께|둘다|네가|건지|기간|예정|동안|얘기|한꺼번|한줄|정보|데이터|항목|합쳐|레코드|합산|칭하|파악|그중|그게|둘|연결해|하루씩|정상|보통|따로|차례|최대한|정보|겹쳐|정도|바로|이어서)[가-힣]{0,4}")) {
                words.add("내용");
            } else if (word.matches("(?:뭐|어느|언제|누굴|어떻|어떤|무엇|어딨|어때|왜|얼마|뭔|어디|어찌).*")) {
                words.add("어때");
            } else if (word.matches(".*(?:보고|구분|좀|물어|보자|보여|설명|뽑아|부탁|정리|확인|될까|봐줘|알려|공개|보면|알아|볼래|알고싶|알려주|궁금|말해|보싶|체크|알랴|가르쳐|가능|찾아|싶어|부탁|어때|해줘|보여줘|요약|받아볼).*")) {
                words.add("알려줘");
            } else if ((word.startsWith("안") || word.startsWith("못")) && word.length() > 1) {
                words.add(word.substring(0, 1));
                var after = semantic(word.substring(1));
                if (after.isEmpty()) words.add("하다");
                else words.addAll(after);
            } else if (word.matches("(?:있|됐|하다|해왔|할|했던|된|하는|해줄|드려|될|것|거|건|걸|쪽|것만|알|봐|봤|기준|가능|내용|상세|간단|한눈|형식|정도|전체적|궁금|들어있|들어가|나타나|맞는지|하는지|받아볼|함께|나눠|기준|자세|부탁|요약|관련|각자|딱|먼저|한번|주겠|이어서|봐야|볼|답변|보고서|부분|보려|따로|순서대로|했|있을|기존|알려|정리|줘|보자|동안|현황|확인)[가-힣]{0,3}")) {
                words.add("내용");
            } else if (AFFIX.matcher(word).matches() && !word.matches(".*(?:없는|못한|않은|안한|하지|제외|말고|없는지|아닌|만|제한|미만).*")) {
                words.add(word.endsWith("고") || word.endsWith("면서") ? "그리고" : "하다");
            } else if (QUESTION_END.matcher(word).find() && !words.isEmpty()) {
                words.add("인지");
            } else {
                if (word.matches("(?:이상|이하|미만|초과|넘는|넘긴|미만인|이상인|이하인|넘긴|넘은|안되는|적은|이후|이전에|넘게|대비|보다|많이|가량|이상으로|이하면|미만이면|이상이면|이상만|이하만).*")) {
                    words.add(word.matches("(?:이하|미만|안되는|적은).*") ? "낮다" : "이상");
                    continue;
                }
                if (word.matches(".*(?:보다|부터|까지|만|말고|이라도|제외)$")) return List.of();
                if (word.matches("(?:뿐|대로|정보|결과|상태|최근|근황|현재|지금|쭉|표|요약|합|관련|총|추가|정확|각|별|한줄|최근|자체|정리|담당|추가|포함|가장|흐름|정도|변화|오늘|함께|기간|전체|그것|대상|현|실제|건수|세부|상세|같이|같은|참고|실적|요즘|기준|간단|얼마|최신|각각|모든|한데|일자|상태|진행|수치|추세|범위)(?:[가-힣]{0,3})")) {
                    words.add("내용");
                    continue;
                }
                words.add("미확인조건");
            }
        }
        if (!PURPOSE.matcher(String.join(" ", words)).find() && !continuation) return List.of();
        return List.copyOf(words);
    }
}

