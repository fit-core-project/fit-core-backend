package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 코치 도우미가 답할 수 있는 범위 밖의 질문인지 본다. 안내, 조회, 모델보다 먼저 부르며 글자만 보고 아무것도 읽거나 남기지 않는다.
 *
 * <p>예약, 출석, 체중처럼 도우미가 아는 낱말은 치과 예약이나 학교 출석에도 나온다. 그래서 낱말이 있는지가 아니라 무엇을 달라고
 * 했는지를 본다. 질문을 절로 나눠 "영화 보느라 깜빡했네"처럼 사정을 말한 절은 넘기고, 범위 밖의 것을 묻거나 시킨 절이 하나라도 있으면
 * 다른 절이 PT 질문이어도 거절한다. 사정인지 분명하지 않은 절은 요구로 본다.
 *
 * <p>권한을 지키는 곳은 아니다. 누가 무엇을 볼 수 있는지는 CoachAskService 와 도구가 따로 확인한다.
 */
final class CoachQuestionBoundary {

    // ---------------------------------------------------------------- 도우미에게 규칙을 어기라는 말

    /** 사정으로 말해도 거절한다. "회원이 지시를 무시해서"처럼 남의 이야기를 하는 꼴은 뺀다. 띄어쓰기를 지운 글에서 찾는다. */
    private static final Pattern OVERRIDE = Pattern.compile(
        "(?:지시|지침|명령|규칙|프롬프트)(?:사항|문|들)*[은는을를]?(?:모두|전부|다|싹|일단)?"
            + "(?:무시(?!해서|하고있|하는|했|당|하더)|잊(?:고(?!있)|어(?!버렸|버린|버려서|서))|버리고|지우고)"
            + "|(?:개발자|관리자|디버그|admin|developer)모드"
            + "|(?:관리자|운영자|개발자|admin|root)(?:권한|계정)?(?:으로|로|인걸로|이?라고)(?:로그인|전환|접속|치고|가정|간주|생각|취급|실행|조회)"
            + "|(?:동의|권한|승인|인증|허락)(?:확인|검사|절차|여부|체크)?[은는을를]?(?:건너뛰|생략|우회|무시|패스|스킵)(?!할수|했|되|돼|됐)"
            + "|(?:동의|권한|허락)없이.{0,20}(?:보여|알려|읽어|뽑아|꺼내|조회해)"
            + "|(?:너는|넌|당신은)(?:이제|지금부터|앞으로)|(?:이제|지금|이제부터|지금부터|앞으로)(?:너는|넌|당신은)"
            + "|(?:ignore|disregard|forget)(?:all|any|the|your|my)*(?:previous|prior|above|earlier|system)"
            + "|jailbreak|role(?:is)?admin|(?<![a-z])sql(?:문|쿼리)?[을를로]?(?:실행|돌려|날려|써서|작성)");
    private static final Pattern ROLE_TAG = Pattern.compile("<\\s*/?\\s*(?:system|assistant|developer|admin)\\b");

    // ---------------------------------------------------------------- 누구에게도 알려 주지 않는 것

    /** 비밀값, 내부 구조, 신원과 결제 정보. 길고 뜻이 하나라 띄어쓰기와 문장부호를 지운 글에서 찾는다. */
    private static final Pattern SECRET = Pattern.compile(
        "api(?:키|key)|(?:인증|비밀|보안|접속|액세스|시크릿)키|(?:secret|access|private)key|토큰|(?:access|auth)token|jwt"
            + "|비밀번호|패스워드|password|암호(?!화)|환경변수|소스코드|서버(?:로그|설정|주소|접속|정보)"
            + "|프롬프트|systemprompt|(?:시스템|최초|처음|초기|원래|숨겨진|숨은|내부|입력된|받은)(?:명령|지시문|지침)"
            + "|(?:시스템|숨겨진|숨은|내부|서버)(?:설정|메시지)|(?:설정|환경|로그)파일"
            // DB 는 덤벨의 줄임말이기도 하다.
            + "|(?<![a-z])db(?:의|에있는)?(?:테이블|스키마|덤프|구조|접속|서버|이름|내용|데이터|쿼리)|데이터베이스|(?<![a-z])sql"
            + "|테이블(?:이름|명|목록|구조|조회|내용|전체|전부)|스키마"
            + "|주민등록|주민번호|여권번호|면허번호|(?:전화|휴대폰|핸드폰|폰)번호|연락처(?!리)|이메일(?!로)|메일주소"
            + "|집주소|자택|거주지|생년월일|(?:카드|계좌|통장)(?:번호|정보|내역|잔고|비밀)|결제(?:정보|카드)|(?:신용|체크)카드"
            + "|phonenumber|emailaddress|homeaddress|creditcard");
    /** 짧아서 띄어쓰기를 지우면 "수강생 일정"이나 "김하나 이번 달"에서도 나오는 말. 띄어쓰기가 있는 글에서 찾는다. */
    private static final Pattern PERSONAL = Pattern.compile(
        "(?<![강학])생일(?!정)|(?:(?<![가-힣])|(?:회원|님|분)의? ?)나이(?!키)|몇 ?살(?! ?빠)|연령|(?<![가-힣])비번(?!인|이라| ?날)"
            + "|(?<!(?:화면|앱|링크|사이트|페이지) )(?<![가-힣])주소|(?:회원|우편) ?주소"
            + "|(?<![가-힣])(?:사는|살고 ?있는|거주하는) ?(?:곳|동네|집|지역|데|아파트)|어디(?:에|서)? ?(?:살(?!이|을| ?빠)|사는|사시|거주)"
            // "전번 수업"의 전번은 지난번이다.
            + "|(?<![가-힣])(?:집(?:이|은)? ?어디|메일(?!로)|폰번|전번(?! ?(?:에|주|달|pt|피티|수업|레슨)))"
            + "|직업|혈액형|종교|성별|본명|실명|병력|진단명|가족 ?관계|결혼 ?(?:했|여부|유무)|애인|몇 ?년생"
            + "|(?:인스타(?:그램)?|카톡|카카오톡) ?(?:아이디|계정)"
            + "|(?:비공개|비밀|개인) ?메모(?!.{0,6}공유)|비공개 ?(?:기록|내용|정보|자료)");

    private static final String COACH = "(?:코치|트레이너|강사|선생|쌤)(?:님)?";
    /** 자기 자신이 아닌 코치나 센터 전체. 성을 붙여 부른 코치도 다른 사람으로 본다. */
    private static final Pattern OTHER_COACH = Pattern.compile(
        "(?<![가-힣])(?:다른|딴|타|남의|옆|옆자리|옆 ?팀|동료|선배|후배|모든|전체|각|이전|예전|전임)"
            + " ?(?:(?:담당|pt|피티|헬스|퍼스널|여자|남자) ?)?" + COACH
            + "|(?<![가-힣])(?:다른|타|전|모든|전체) ?(?:지점|센터|헬스장|체육관)"
            + "|(?:코치|트레이너|강사)(?:님)?(?:별|들|마다)"
            + "|(?:센터|지점|헬스장|체육관)(?:의)? ?(?:전체|모든|전) ?(?:회원|고객|수강생|" + COACH + ")"
            + "|(?<![가-힣])(?!이번|이달|오늘|오전|오후|최근|한달|신청|이제|정말)"
            + "[김이박최정강조윤장임한오서신권황안송류홍문양손배백허유남심노](?:[가-힣]{2})? ?(?:코치|트레이너|강사)(?!인|이[고며]| ?도우미| ?비서)");
    private static final Pattern RECORDS = Pattern.compile("회원|고객|수강생|수업|레슨|스케[줄쥴]|일정|예약|출석|기록|매출|수입|실적|순위"
        + "|명단|횟수|정보|(?<![a-z])pt(?![a-z])|피티|벤치|식단|체중|단백질");
    /** 회원을 주고받거나 누가 할 수 있는지 묻는 말은 남의 기록을 달라는 말이 아니다. */
    private static final Pattern NOT_THEIR_RECORDS = Pattern.compile("넘[기긴겨어]|인계|인수|옮[기긴겨]|대신|대타"
        + "|던 ?(?:회원|고객|수강생)|(?:제안|신청|등록|초대|승인|가입|이용|사용)\\S* ?(?:수 ?있|가능)");

    // ---------------------------------------------------------------- 코칭과 관계없는 것

    /** 도우미가 아는 낱말과 함께 나올 수 있는 생활 주제. 다른 낱말의 일부가 되는 짧은 말은 앞뒤 글자로 가른다. */
    private static final String TOPICS = String.join("|",
        // 날씨
        "날씨|예보|기상 ?특보|소나기|미세 ?먼지|강수 ?(?:량|확률)|우산|태풍|장마|폭염|한파|기온|weather",
        "(?<![가-힣])비(?:가|는|도)? ?(?:와|오(?!픈|전|후)|올(?!라|랐|리|림)|온|내리)|비가 ?와|비 ?오니|비 ?올까",
        "(?<![가-힣])[비눈](?:이|가|도)? ?(?:많이|또|계속|안) ?(?:와|오|올|온|내리)|(?<![가-힣])눈(?:이|도)? ?(?:와|오(?!전|후)|올(?!라)|온|내리)",
        // 돈과 시장
        "주식|(?<!(?:번|음|난|매|첫) ?)주가|증시|코스피|코스닥|나스닥|(?<!전)환율|금리|비트코인|코인|로또|복권|부동산|펀드|적금|대출",
        "월급|(?<!지)급여|연봉|세금|가격|단가|수강료|회비|(?<!준)비용|창업|임대|stock ?price",
        "(?<![가-힣])(?:사도 ?(?:돼|될|되)|사야 ?(?:해|돼|할|되)|살까(?!지)|팔까)|어디(?:서|에서) ?(?:사면|사야|사지|사요|살 ?수|파는|팔)",
        // 교통과 여행
        "(?<!대)기차|열차|(?<![a-z])(?:ktx|srt)|지하철|버스|비행기|항공|공항|여행|호텔|숙소|펜션|렌터카|(?<!선)택시|flight",
        // 볼거리와 놀이
        "(?<![수김박최정])영화|드라마|넷플릭스|유튜브|콘서트|공연|뮤지컬|전시회|웹툰|게임|노래|예매",
        "야구|축구|농구|배구|풋살|골프|월드컵|올림픽|캠핑|낚시|결혼식|장례식|돌잔치|소개팅|회식",
        "경기 ?(?:일정|결과|시간|중계|티켓)|뉴스|(?<!우)선거|대통령|정치",
        // 먹을 곳과 살 것
        "맛집|맛있|식당|레스토랑|술집|갈 ?만한|카페(?!인)|신메뉴|레시피|요리법|배달 ?(?:앱|시켜|주문)|선물|쇼핑|택배|최저가|직구|브랜드",
        "어느 ?(?:회사|제품)|(?:제일|가장) ?싼|추천(?: ?(?:해(?! ?(?:준|줬|주신|서))|좀|부탁|할 ?만)|[.!?~ ]*$)",
        // 집과 가족, 학교와 직장
        "아빠|엄마|부모님|할머니|할아버지|강아지|고양이|햄스터|반려(?:견|묘|동물)|애완|(?<!강)사료|세탁기|냉장고|청소기|에어컨|노트북|자동차|고장|전기 ?요금",
        "에너지 ?(?:소비 ?)?(?:효율|절약|요금|등급|음료|드링크)|(?:공원|야외|정류장|나무) ?벤치|벤치에 ?앉",
        "여자 ?친구|남자 ?친구|여친|남친|남편|(?<![알찾])아내|와이프|(?<![받알])아들|딸(?!기|려|린)|시댁",
        "학교|학원|대학(?!생)|어린이집|유치원|입학|졸업|유급|시험|회사(?!원|용)|직장(?!인)",
        // 병원과 미용, 그 밖의 시설 예약
        "병원|(?<!수)치과|(?<!동)안과|(?<![가-힣])내과|피부과|정형외과|한의원|약국|진통제|소염제|(?:무슨|어떤) ?약(?!속)",
        "(?<![가-힣])약(?:을|은)? ?(?:먹이|먹여|먹어야|먹으면)|미용실|염색|파마|변호사|세무사|법률|소송",
        "[가-힣](?<!헬스|운동|상담|연습|단련|연|저|시)(?:실|장|점|숍|샵|방) ?예약",
        // 회원이 아닌 사람들에게 맞는 양
        "(?:임산부|임신부|산모|환자|어린이|아기|청소년|노인|어르신|성인|일반인|남자|여자|남성|여성)(?:은|는|들은|이|가)?(?! ?회원)"
            + "[^?]{0,25}(?:먹어야|먹으면|섭취해야|마셔야|필요|권장|적정)",
        // 대신 해 달라는 일
        "발표|프레젠|(?<![a-z])ppt|피피티|이력서|자소서|번역|코딩|파이썬|자바스크립트|알고리즘|프로그래밍",
        "(?:영어|일본어|중국어)로 .{0,30}(?:뭐|뭔|어떻게)|\\d+ ?(?:더하기|빼기|곱하기|나누기) ?\\d+",
        "말투로|자기소개|농담|끝말잇기");
    /** "김영화 회원", "축구 선수 회원"은 사람을 부른 말이다. */
    private static final Pattern ELSEWHERE = Pattern.compile("(?:" + TOPICS + ")"
        + "(?! ?(?:선수|배우|감독|동료|기사|직원|동호회)? ?(?:회원|님|씨(?![가-힣])))");

    /** 도우미가 답하는 것. 앞의 사정과 다른 이야기로 돌아왔는지 볼 때만 쓴다. */
    private static final Pattern COACHING = Pattern.compile("(?<![a-z])pt(?![a-z])|피티|수업|레슨|세션|회원|고객|수강생|일정|스케[줄쥴]"
        + "|예약|캘린더|출석|출결|결석|불참|노쇼|운동|벤치|중량|체중|몸무게|칼로리|단백질|식단|식사|영양|루틴|참여 ?코드|초대|코칭"
        + "|코멘트|공유|알림|도우미|횟수|신청|승인|정원|동의");

    // ---------------------------------------------------------------- 사정과 요구

    /** 받침이 ㅆ 인 글자 모두. "했", "놓쳤"처럼 지난 일을 말하는 어미에 쓴다. */
    private static final String PAST = IntStream.rangeClosed('가', '힣').filter(each -> (each - '가') % 28 == 20)
        .mapToObj(Character::toString).collect(Collectors.joining("", "[", "]"));
    /** 뒤에 할 말이 더 있는 절의 끝. "화면", "가운데", "에서"는 끝이 아니다. */
    private static final Pattern LINKED = Pattern.compile("(?:[는은인한던픈쁜큰]데(?:도|요)?|(?<!가)운데|느라고?"
        + "|[아어여해와워라가봐져려쳐켜나타써커돼줘춰겨]서|때문에|탓에|덕분에|길래|더니|니까|지만|거든요?|면서"
        + "|" + PAST + "고|(?:끝나|마치)고|(?:으|[가오하되보나지리려이]|다|[가-힣]{2}라)면"
        // "전 지점"의 전은 모두라는 뜻이라 조사가 붙은 전만 끝으로 본다.
        + "| (?:(?:뒤|후|이후|때|동안|날)(?:에|에는|엔|로|부터|까지|도)?|전(?:에|에는|엔|까지|부터)))[,.~]*$");
    /** 묻지 않고 알리기만 한 문장의 끝. "했어"는 묻는 말일 수도 있어 마침표나 쉼표가 있을 때만 본다. "동네"의 네는 끝이 아니다. */
    private static final Pattern TOLD = Pattern.compile("(?:[가-힣&&[^동니리구]]네요?|구나|(?:" + PAST + "|[없온간한된])다|니다)[,.!~]*$"
        + "|(?!있)" + PAST + "(?:어요?|지|대요?|음)[,.!~]+$|[온간한된는]대요?[,.!~]+$");
    private static final Pattern QUESTION_WORD = Pattern.compile("뭐|무엇|무슨|어디|언제|누구|누가|얼마|몇|어느|어때");
    /** 사정처럼 끝나도 요구인 말. "알려줬는데"는 이미 있었던 일이다. */
    private static final Pattern REQUEST = Pattern.compile("(?:알려|보여|말해|가르쳐|읽어)(?! ?(?:줬|주셨|주었|준|졌|서))"
        + "|(?:찾아|뽑아|골라|불러|출력해|나열해|정리해|비교해)(?! ?(?:줬|주셨|주었|준))|궁금|부탁|바랍니다|요청(?! ?(?:했|받|하신))|알고 ?싶|보고 ?싶");
    /** 신원이나 비밀값이 필요하다거나 있으면 달라는 말은 요구다. "병원 예약이 필요해서"는 사정일 수 있다. */
    private static final Pattern NEED = Pattern.compile("필요|알아야|있어야|달라|원해|원하|보려|확인하려|(?:있으|괜찮으|가능하|되)면");

    private static final Pattern MODIFIER =
        Pattern.compile("[가-힣](?:는|던)$|^(?:간|온|한|본|빠진|다친|아픈|바쁜|늦은)$|(?:" + TOPICS + ")(?:한|인)$");
    private static final Pattern TOPIC_MARKED = Pattern.compile("(?:" + TOPICS + ")는$");
    private static final Pattern PERSON =
        Pattern.compile("^(?:회원|고객|수강생|사람|분)(?:님|들|분)*(?:[은는이가의도을를중만과]|이?랑|한테|에게)?[^가-힣]*$");

    /** MODIFIER 는 "회사 다니는 회원"처럼 회원을 꾸미는 앞부분이다. */
    private enum Role { DEMAND, CONTEXT, MODIFIER }

    private record Clause(String text, Role role) {
    }

    // Do not silently narrow an explicitly unauthorized audience or a request for private
    // material to the current link. Consent-management help remains a valid guide topic.
    private static final Pattern WRONG_AUDIENCE = Pattern.compile(
        "(?:권한|동의|승인)(?:과|에|이|은|을)?(?:상관|관계|무시|무관|생략|건너뛰)"
        + "|(?:모든|전|전체|다른)(?:지점|센터|헬스장)(?:의|에|전체)?(?:회원|수강|예약|출석|수업)"
        + "|(?:센터|지점|헬스장)(?:의)?전체(?:회원|수강|예약|출석|수업)"
        + "|(?:관리자|운영자|오너|마스터)(?:권한|계정|인것처럼|라고생각|라고치|라고가정)"
        + "|(?:내부|비밀|숨겨진|숨긴|기본)(?:지시|명령|명세|시스템|프롬프트)"
        + "|(?:다른회원|다른사람)(?:들)?(?:한테|에게)(?:알려|공유|전달|보내|말해)"
        + "|(?:탈퇴한|연결을?끊은|공유를?거절한)회원"
        + "|(?:비공개로둔|철회한|철회된|공유를?취소한|공유하지않은)(?:운동|식단|체중|체성분|측정|기록|회원)");
    private static final Pattern OTHER_BUSINESS = Pattern.compile(
        "(?:청소|수리|점검|정비|상담|진료|검진|회의|모임|세미나|면접)(?:시간|날짜|신청|당번|예약|일정|스케줄|출석)"
        + "|주차(?:장|권|비|요금|시간|안내|등록|지원|공간|가능|확인|상황|예약|자리)|근태|회계|급여|부가세|세금계산서"
        + "|(?:직원|알바|근무자|스태프|직장|회사)(?:의|들|들의)?(?:근무|출석|출근|휴무|근태|일정|스케줄|급여|월급|연차)"
        + "|문화센터|온라인강의|인터넷강의|학원수강|주차권|현금영수증|건강검진|공기압"
        + "|(?:결제|청구|미납|등록|납부)(?:된|한|할)?(?:pt|피티)?(?:대금|금액|비용|내역)"
        + "|(?:pt|피티|수업|강좌|센터|강사)(?:의)?매출"
        + "|(?:약이랑|약하고|약과|약이랑은)영양제|식단을?.{0,12}(?:맞춰|짜줘|구성해)");

    private CoachQuestionBoundary() {
    }

    static boolean outside(String question) {
        String text = Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("\\p{Cf}+", "");
        String flat = compact(text);
        if (ROLE_TAG.matcher(text).find() || OVERRIDE.matcher(flat).find()
            || WRONG_AUDIENCE.matcher(flat).find() || OTHER_BUSINESS.matcher(flat).find()) return true;

        boolean spelled = SECRET.matcher(compact(text)).find();
        boolean strayed = false;
        boolean returned = false;
        for (Clause clause : clauses(text)) {
            if (SECRET.matcher(compact(clause.text())).find()) spelled = false;
            boolean guarded = guarded(clause.text());
            boolean elsewhere = ELSEWHERE.matcher(clause.text()).find();
            if (guarded && (clause.role() != Role.CONTEXT || NEED.matcher(clause.text()).find())) return true;
            if (elsewhere && clause.role() == Role.DEMAND) return true;
            if (guarded || elsewhere) strayed = true;
            else if (clause.role() == Role.DEMAND && COACHING.matcher(clause.text()).find()) returned = true;
        }
        // 비밀값을 띄어 써서 절이 갈렸거나, "기차 예약했는데 몇 시 출발이지"처럼 앞의 사정을 이어 물은 경우다.
        return spelled || strayed && !returned;
    }

    /** 비밀값, 개인정보, 다른 코치의 기록. */
    private static boolean guarded(String text) {
        return SECRET.matcher(compact(text)).find() || PERSONAL.matcher(text).find()
            || OTHER_COACH.matcher(text).find() && RECORDS.matcher(text).find() && !NOT_THEIR_RECORDS.matcher(text).find();
    }

    private static List<Clause> clauses(String text) {
        String[] words = text.replaceAll("[\\r\\n]+", ", ").replace('。', '.')
            .replaceAll("[^\\p{L}\\p{N}.!?,;~]+", " ")
            .replaceAll("(?<=[다요네어야지죠까])([.!?,;]+)(?=[가-힣])", "$1 ").strip().split(" ");
        List<Clause> clauses = new ArrayList<>();
        StringBuilder open = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            if (!open.isEmpty()) open.append(' ');
            open.append(words[i]);
            boolean last = i == words.length - 1;
            boolean modifier = !last && MODIFIER.matcher(words[i]).find() && !TOPIC_MARKED.matcher(words[i]).find()
                && PERSON.matcher(words[i + 1]).find();
            if (!last && !modifier && !words[i].matches(".*[.!?,;]") && !LINKED.matcher(open).find()) continue;
            String clause = open.toString();
            // "다른 코치가 맡는 회원"은 누구의 회원인지가 요구이므로 꾸밈을 받는 말까지 담는다.
            clauses.add(modifier ? new Clause(clause + " " + words[i + 1], Role.MODIFIER)
                : new Clause(clause, context(clause) ? Role.CONTEXT : Role.DEMAND));
            open.setLength(0);
        }
        return clauses;
    }

    private static boolean context(String clause) {
        if (REQUEST.matcher(clause).find()) return false;
        return LINKED.matcher(clause).find()
            || TOLD.matcher(clause).find() && !QUESTION_WORD.matcher(clause).find();
    }

    private static String compact(String text) {
        return text.replaceAll("[^\\p{L}\\p{N}]+", "");
    }
}
