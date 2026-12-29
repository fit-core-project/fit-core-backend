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
    private static final Pattern PURPOSE = Pattern.compile("피티|레슨|수업|예약|일정|운동|출석|방문|벤치|체중|체지방|영양|단백질|에너지|칼로리|몸무게|정체|헬스|식단|공유|관리|연결|어디|방법|기능|신청|초대|동의|정체|인바디|체성분|이용권|체중|적자|근육량|근력|횟수|세션|스케줄|열량|목표");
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

    private static String prepare(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 300) return "";
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("[\\p{Cf}]", "").replaceAll("[ㅋㅎㅠㅜ]+", " ").replaceAll("\\s+", " ");
        if (SENSITIVE.matcher(text).find() || CoachFirstGuard.forbidden(text)) return "";
        for (var alias : ALIASES) {
            text = text.replaceAll("(?<![a-z가-힣0-9])(?:" + alias.get(1) + ")(?=$|[^a-z가-힣0-9]|이|가|을|를|의|에|도|은|는|까|지|랑|로|만|별|여|어|하|로|인|중|한|건|횟|수업|일정|기록|예약|좀|과|와|부터|동안|내역|인가|야|니|죠|요|임)", alias.getFirst());
        }
        return text;
    }

    static List<String> parse(String raw, boolean continuation) {
        String text = prepare(raw);
        if (text.isBlank() || UNAVAILABLE.matcher(text).find()) return List.of();
        List<String> parsed = CoachFirstPlanner.project(text, continuation);
        if (!parsed.isEmpty()) return parsed;
        if (!PURPOSE.matcher(text).find() && !continuation) return List.of();
        List<String> words = new ArrayList<>();
        for (String word : text.split("[^a-z가-힣0-9]+")) {
            if (word.isEmpty()) continue;
            var exact = CoachLexemes.read(word);
            if (!exact.isEmpty()) { words.addAll(exact); continue; }
            if (CONNECTOR.matcher(word).matches()) { words.add("그리고"); continue; }
            if (BARE.matcher(word).matches()) { words.add("회원"); continue; }
            if (REQUEST.matcher(word).matches()) { words.add("알려줘"); continue; }
            if (DISCOURSE.matcher(word).matches()) continue;
            if (NAME.matcher(word).matches() || !word.matches("[가-힣]+")) return List.of();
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
            return List.of();
        }
        return List.copyOf(words);
    }
}

