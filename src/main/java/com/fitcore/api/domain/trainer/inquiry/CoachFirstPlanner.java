package com.fitcore.api.domain.trainer.inquiry;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Concept;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 계획 v3. 질문을 공유 낱말 목록(/coach_terms.txt)의 낱말로 다시 적어 한 번만 보내고, 조회할 도구 1~3개와 답의 틀을 받는다.
 *
 * <p>질문 원문, 이름, 숫자, 식별자는 보내지도 기록하지도 않는다. 횟수, 금액 예약, 정산은 aiRestClient 에 걸린 PaidAiInterceptor 가
 * 맡고, 다시 보내지 않는다. 고른 도구의 권한은 그 도구가 따로 확인한다.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
class CoachFirstPlanner {
    private static final int VERSION = 3;
    private static final int MAX_BODY = 1024;
    private static final int MAX_TERMS = 80;
    private static final int MAX_TOOLS = 3;
    private static final int MAX_HISTORY = 3;
    private static final String CLARIFY = "CLARIFY";
    private static final Set<String> TEMPLATES = Set.of("DIRECT", "SUMMARY", "COMPARE", "STEPS", CLARIFY);
    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    /** tools 가 비어 있으면 거절이고 template 은 CLARIFY 다. 다른 방법으로 다시 답하지 않는다. */
    record Plan(List<CoachIntentPlanner.Tool> tools, String template) {
    }

    private static final Plan REFUSED = new Plan(List.of(), CLARIFY);

    private record Turn(String topic, String period) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    private record Request(int version, List<String> terms, boolean selected, String topic, String period,
                           List<Turn> history) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    private static final Turn NOTHING_BEFORE = new Turn(Topic.UNKNOWN.name(), Period.TODAY.name());

    private final RestClient aiRestClient;
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final boolean enabled;

    /** planner-enabled 는 유료 계획 전체의 스위치다. 꺼져 있으면 v3 도 보내지 않는다. */
    CoachFirstPlanner(RestClient aiRestClient, SecurityUtils securityUtils, TrainerAccess access,
                      @Value("${fit.trainer.help.planner-enabled:false}") boolean plannerEnabled,
                      @Value("${fit.trainer.help.first-enabled:false}") boolean firstEnabled) {
        this.aiRestClient = aiRestClient;
        this.securityUtils = securityUtils;
        this.access = access;
        this.enabled = plannerEnabled && firstEnabled;
    }

    /**
     * 트랜잭션 밖에서 부른다. 안에서 부르면 보내지 않고 null 이다.
     *
     * @param last    바로 앞 답의 주제. 없으면 history 의 마지막 것을 쓴다.
     * @param history 같은 회원에게 답한 주제와 기간. 오래된 것부터 3개까지이고, 계약에 없는 값이 하나라도 있으면 보내지 않는다.
     * @return 계획을 받지 못했으면 null. 모델이 거절했거나 답이 계약과 다르면 도구가 없는 CLARIFY
     */
    Plan plan(String dated, boolean selected, Subject last, When period, List<CoachAskRequest.Context> history) {
        if (!enabled) return null;
        int sent = 0;
        int turns = 0;
        try {
            List<Turn> before = turns(history);
            turns = before.size();
            Turn now = last != null ? turn(last, period == null ? last.usual() : period)
                : before.isEmpty() ? NOTHING_BEFORE : before.getLast();
            if (CoachFirstGuard.forbidden(dated)) return done("PRIVACY", null, 0, turns);
            if (Topic.UNKNOWN.name().equals(now.topic()) && dated.matches("(?:솔직히|정말|빨리|좀|자세히|[ ]|알려줘|부탁해|보여줘|설명해|[!?])+")) return done("NO_TOPIC", null, 0, turns);
            List<String> exact = CoachLexemes.read(dated);
            List<String> terms = terms(dated, !Topic.UNKNOWN.name().equals(now.topic()));
            if (CoachSpeech.uncertain(terms) && dated.matches(".*(?:동의|허가|공유|접근|정보제공|허용|권한|마이페이지|대신|시설|정비|수리|빌리|대여|대관).*")
                && CoachDocsQuery.title(dated) == null) return done("UNCLEAR_PERMISSION", null, 0, turns);
            if (terms.isEmpty() || terms.size() > MAX_TERMS) return done("UNREADABLE", null, 0, turns);
            sent = terms.size();

            String trainerId = securityUtils.getCurrentUserId();
            // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
            long epoch = access.epoch(trainerId);
            access.requireTrainer(trainerId);
            if (foreignPersona()) return done("FOREIGN", REFUSED, sent, turns);
            Plan plan = ask(new Request(VERSION, terms, selected, now.topic(), now.period(), before));
            if (!access.sameEpoch(trainerId, epoch)) return done("REVOKED", REFUSED, sent, turns);
            if (plan == null) return done("UNCONFIRMED", null, sent, turns);
            String branch = plan.tools().isEmpty() ? "REFUSED" : exact.isEmpty() ? "PROJECTED" : "EXACT";
            return done(branch, plan, sent, turns);
        } catch (RuntimeException e) {
            // 예외에는 주소, 응답, 받은 값이 섞일 수 있어 남기지 않는다.
            return done("UNAVAILABLE", null, sent, turns);
        }
    }

    /**
     * 이 질문으로 보내는 낱말. 받은 도구가 질문에 근거가 있는지 볼 때도 같은 낱말을 써야 한다. continues 는 앞에서 답한 주제가
     * 있는지다.
     */
    static List<String> terms(String dated, boolean continues) {
        if (dated == null || dated.length() > 300) return List.of();
        dated = dated.replaceAll("들어가 *있", "예정 있").replaceAll("보내는 *방법", "공유 방법")
            .replaceAll("연결을? *끊(?:는|을) *수? *있는", "연결 철회 방법")
            .replaceAll("하고 *(?=(?:이번|지난|다음|이달|저번|요즘|최근))", " 그리고 ")
            .replaceAll("(?<=[가-힣])이?랑 *(?=(?:이번|지난|다음|이달|저번|요즘|최근))", " 그리고 ");
        List<String> exact = CoachLexemes.read(dated);
        if (!exact.isEmpty()) {
            if (dated.matches(".*(?:빼고\\s*있|지\\s*않|[?!.]\\s*[가-힣]).*")) {
                var ordered = project(dated, continues);
                if (!ordered.isEmpty()) return ordered;
            }
            return exact;
        }
        var projected = project(dated, continues);
        if (!projected.isEmpty()) return projected;
        var spoken = CoachSpeech.parse(dated, continues);
        // An isolated measurement is never a question for a model. A longer request can refer to a
        // private criterion. It becomes a typed slot, without digits or units taken from the user.
        if (spoken.isEmpty() && CoachPrivateSlots.hasScope(dated)) spoken = CoachPrivateSlots.parse(dated);
        return !spoken.isEmpty() && spoken.size() <= MAX_TERMS && spoken.stream().allMatch(w -> VOCABULARY.contains(w) || CoachPrivateSlots.privateTerm(w) || Set.of("미확인조건", "미확인수량").contains(w)) ? spoken : List.of();
    }

    /** 정해진 갈래 이름과 개수만 남긴다. */
    private static Plan done(String branch, Plan plan, int terms, int turns) {
        log.info("event=coach_first_plan branch={} terms={} history={} calls={}", branch, terms, turns,
            plan == null ? 0 : plan.tools().size());
        return plan;
    }

    /** 받은 글자가 아니라 그 값과 같은 열거값의 이름을 보낸다. */
    private static List<Turn> turns(List<CoachAskRequest.Context> history) {
        if (history == null) return List.of();
        if (history.size() > MAX_HISTORY) throw new IllegalArgumentException("history");
        return history.stream().map(each -> {
            Subject subject = Subject.of(each.topic());
            if (subject == Topic.UNKNOWN) throw new IllegalArgumentException("history");
            return turn(subject, When.of(each.period()));
        }).toList();
    }

    private static Turn turn(Subject subject, When period) {
        if (!subject.allows(period)) throw new IllegalArgumentException("period");
        return new Turn(subject.name(), period.name());
    }

    /** 샌드박스 로그인인데 그 소유자의 합성 계정이 아닌지. */
    private static boolean foreignPersona() {
        Authentication login = SecurityContextHolder.getContext().getAuthentication();
        return login != null && login.getPrincipal() instanceof SandboxPrincipal sandbox
            && !sandbox.getOwnerId().equals(sandbox.getUser().getSandboxOwnerId());
    }

    private Plan ask(Request plan) {
        return aiRestClient.post().uri("/coach-plan")
            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).body(plan)
            .exchange((request, response) -> response.getStatusCode().value() == 200
                && modelRan(request.getHeaders(), response.getHeaders())
                ? decode(response.getBody().readNBytes(MAX_BODY + 1)) : null);
    }

    /** 이번 예약으로 모델을 실제로 불렀다는 영수증이 있어야 AI 의 답이다. */
    private static boolean modelRan(HttpHeaders sent, HttpHeaders received) {
        List<String> reservation = sent.get(PaidAiInterceptor.RESERVATION_ID_HEADER);
        return reservation != null && reservation.equals(received.get(PaidAiInterceptor.RESERVATION_ID_HEADER))
            && List.of("SETTLED").equals(received.get("X-Fitcore-Usage"));
    }

    /** 계약과 정확히 같은 답만 받는다. 조금이라도 다르면 일부만 살리지 않고 전체를 거절한다. */
    static Plan decode(byte[] body) {
        if (body.length > MAX_BODY) return REFUSED;
        try {
            JsonNode envelope = JSON.readTree(body);
            JsonNode calls = envelope.path("toolCalls");
            JsonNode template = envelope.path("template");
            if (!envelope.isObject() || envelope.size() != 3 || !envelope.path("version").isInt()
                || envelope.path("version").intValue() != VERSION || !template.isTextual()
                || !TEMPLATES.contains(template.textValue()) || CLARIFY.equals(template.textValue())
                || !calls.isArray() || calls.isEmpty() || calls.size() > MAX_TOOLS) return REFUSED;
            List<CoachIntentPlanner.Tool> tools = new ArrayList<>();
            List<CoachIntentPlanner.Tool> settled = new ArrayList<>();
            for (JsonNode call : calls) {
                JsonNode arguments = call.path("arguments");
                if (!call.isObject() || call.size() != 2 || !call.path("name").isTextual()
                    || !arguments.isObject() || arguments.size() != 1 || !arguments.path("period").isTextual()) return REFUSED;
                Subject subject = Subject.of(call.get("name").textValue());
                String said = arguments.get("period").textValue();
                When period = "DEFAULT".equals(said) ? null : When.of(said);
                // 같은 도구를 다른 두 기간으로 부르는 비교는 되지만, 기본값까지 풀었을 때 같은 조회는 안 된다.
                var resolved = new CoachIntentPlanner.Tool(subject, period == null ? subject.usual() : period);
                if (subject == Topic.UNKNOWN || !subject.allows(resolved.period()) || settled.contains(resolved)) return REFUSED;
                settled.add(resolved);
                tools.add(new CoachIntentPlanner.Tool(subject, period));
            }
            return new Plan(List.copyOf(tools), template.textValue());
        } catch (IOException | RuntimeException invalid) {
            return REFUSED;
        }
    }

    // ---------------------------------------------------------------- 모르는 말이 섞인 질문

    /*
     * CoachLexemes 는 모르는 말이 하나라도 있으면 전체를 비운다. 여기서는 빼도 누구의 무엇을 언제 묻는지가 달라지지 않는 말만 빼고
     * 나머지를 말한 순서대로 적는다. 이름, 숫자, 다른 기간, 회원을 거르는 조건, 비교 상대처럼 빼면 질문이 달라지는 말이 있으면 비운다.
     */

    private static final int LONGEST = 500;
    /** 함께 읽을 어절 수. "다음 주", "늘지 않았어"처럼 띄어 쓴 말을 하나로 읽는다. */
    private static final int SPAN = 6;
    private static final Set<String> VOCABULARY = vocabulary();

    private static final Pattern SENTENCE = Pattern.compile("([^.,!?;:\\n]+)([.,!?;:\\n]*)");
    private static final Pattern RANGE = Pattern.compile("(?<=[\\p{L}\\p{N}])[~\\-\u2013\u2014](?=[\\p{L}\\p{N}])");
    private static final Pattern HANGUL = Pattern.compile("[가-힣]+");
    /** 받침이 ㅆ 인 글자. 지난 일을 말하는 어미다. */
    private static final String PAST = IntStream.rangeClosed('가', '힣').filter(each -> (each - '가') % 28 == 20)
        .mapToObj(Character::toString).collect(Collectors.joining("", "[", "]"));
    private static final Pattern HEARSAY = Pattern.compile("(" + PAST + "|없)다(?:는데|던데)");

    /** 뒤에 할 말이 더 있는 어절. 문장에서 이 앞은 묻는 것이 아니라 사정이다. */
    private static final Pattern LINKED = Pattern.compile("(?:(?:[는은인운한던]데(?:도|요)?|니까|[아어해돼여워와려져라]서|느라고?|지만|길래|더니|"
        + PAST + "고)|때문에|덕분에|탓에)$");
    /** 다음 말을 꾸미지 않고 끝나거나 이어지는 용언. 꾸미는 꼴은 회원을 거르는 조건일 수 있어 넣지 않는다. */
    private static final Pattern PREDICATE = Pattern.compile(LINKED.pattern() + "|" + PAST + "(?!던)|(?:려고|려면|으면|하면|되면|다면|하고|되고|한다"
        + "|된다|니다|세요|[어아해돼네군까]요|나요|[는은인한된던]가요?|거든|더라고?|면서|도록|[는을할될]지|[을할될]까|하지|(?<!에)게|해야|돼야)$");

    private static final String JOSA = "(?:들)?(?:이나|나|이랑|랑|이라|이고|이야|야|인지|인|에서|에는|에|으로|로|하고|과|와|이|가|은|는|을|를|의|도|만)?"
        + "(?:보다|부터|까지)?(?:는|도|요)?";
    /** 빼면 비교나 범위의 한쪽이 사라지는 조사. */
    private static final Pattern MARK = Pattern.compile("(보다|부터|까지)(?:는|도|요)?$");
    private static final Pattern NEEDS_OPERAND = Pattern.compile("(?:보다|부터|까지|처럼|마다|말고|빼고|제외|만)(?:는|도|요)?$");

    /** 빼도 묻는 것이 달라지지 않는 말. CoachLexemes 가 적을 낱말이 없다고 읽는 말도 여기에 있어야 한다. */
    private static final Pattern FILLER = Pattern.compile("(?:그런데|근데|그래서|그래도|하지만|그러니까|그니까|아무튼|암튼|어쨌든|진짜로?|정말로?|그냥|걍"
        + "|일단|우선|먼저|혹시나?|안녕(?:하세요)?|부탁[가-힣]*|감사[가-힣]*|고마[가-힣]*|저기요?|음+|흠+|아+|어+|네+|넵|응|조금|조금씩|약간|살짝|너무|되게|엄청"
        + "|무척|꽤|제법|대충|대략|자세히|자세하게|간단히|간단하게|깔끔하게|한눈에|한꺼번에|빨리|얼른|제발|사실|솔직히|아마도?|거의|별로|자꾸|항상|맨날"
        + "|벌써|이미|드디어|결국|역시|특히|주로|원래|갑자기|천천히|따로|직접|바로|이렇게|그렇게|저렇게|이런|그런|이거|그거|이게|그게|거|것|게|건|걸"
        + "|거야|거지|건지|건가요?|수|때문에|덕분에|탓에|대해서?|관해서?|관련해서?|대한|관한|같아서?|같아요?|같은데|싶어서?|싶은데|싶어요?|이제|지금"
        + "|현재|쫙|싹|저도?|나도?|난)");

    /** 답할 수 없는 때. 빼면 다른 기간으로 답하게 된다. */
    private static final Pattern OTHER_TIME = Pattern.compile("^(?:그저께|그제|엊그제|글피|작년|재작년|올해|내년|지난해|상반기|하반기|새벽|오전|오후|저녁"
        + "|아침|점심|밤에?$|연휴|명절|설날|추석|연말|연초|월말|월초|초반|중순|하순|전날|다음날|옛날|예전|그동안|여태|지지난|저저번|다다음|다음달|담달|개월|주차)");
    private static final Pattern NUMERAL = Pattern.compile("(?:한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|스무|서너|두세|절반|반|[일이삼사오육칠팔구십백천]{1,3})"
        + "(?:번|회|명|개|주|달|일|시|시간|키로|분|번째|배)?(?:만|도|은|는|이|가|을|를|씩|이나|정도|이상|이하|쯤)*");
    /** 회원을 부르는 말이 붙었거나 사람에게만 붙는 조사가 있는 말, 성으로 시작하는 세 글자. */
    private static final Pattern NAME = Pattern.compile("[가-힣]{2,4}(?:회원|고객|수강생|님|씨|쌤|코치|트레이너|선생)[가-힣]{0,3}"
        + "|[가-힣]{2,4}(?:한테|에게|께서?)(?:는|도)?|[가-힣]{2}이(?:가|는|도|랑|의|네)"
        + "|[김이박최정강조윤장임한오서신권황안송류홍문양손배백허유남심노하곽성차주우구민진지엄채원]"
        + "[가-힣]{2}(?:이|가|은|는|의|도|을|를|랑|와|과)?");

    /** 뜻이 하나인 입말. 오른쪽은 목록의 낱말이고 앞에서부터 처음 맞는 것을 쓴다. */
    private static final Map<Pattern, List<String>> NOUNS = meanings(JOSA, """
        살=체중
        뱃살=체지방
        근육|근육양=근육량
        근손실=근육량 감소
        다이어트=감량
        벌크업|벌크=증량
        회원권|정기권=이용권
        시간표|타임테이블|캘린더|예약표=일정
        그래프|차트|경향|트렌드=추이
        슬럼프|답보=정체
        끼니|밥|음식|식습관=식사
        땡땡이=결석
        평소=평균
        저번=지난
        요번=이번
        매주|주별=주간
        매달|매월|월별=월간
        매일|날마다=각 하루
        최다=가장 많다
        최소=가장 적다
        상위권=높다
        하위권=낮다
        vs|versus=비교
        bmi=체성분
        1rm|원알엠=최고 무게
        성과|성적=기록
        스트렝스=근력
        웨이트=운동
        고객|고객님|손님|수강생|멤버|분들=회원
        리포트|보고서|브리핑=요약
        이유=왜
        날=날짜
        중=중
        제|나의|저의=내
        외에|이외에|이외=제외
        """);
    private static final Map<Pattern, List<String>> VERBS = meanings("[가-힣]*", """
        챙[기겨긴길겼]|지[키켜켰킨킬]|맞[추춰췄춘출]=채우다
        드[시셨신]=먹다
        자주|잦[은아았다]|빈번=많다
        좋아[지졌진질져]|나아[지졌진질져]|향상|발전|성장|진전=개선
        안좋|나빠|나쁘|나쁜|악화=부진
        높아|올라[가간갔갈오]|커[지졌진]|세[졌진]|강해=오르다
        낮아|내려[가간갔갈오]|약해|작아[지졌진]=떨어지다
        멈[추췄춘춰]|막[히혔힌혀]|주춤=정체
        옮[기겨긴길겼]|미[루뤄룬뤘룰]|바[꾸꿔꿀꾼꿨]|당[기겨긴길겼]|조정=변경
        지[우워운웠울]=삭제
        고[치쳐친쳤칠]=수정
        넣|만들|만드|추가=추가
        보내|보낸|보냈|전송|발송=공유
        견[주줘줬준]=비교
        모자[라란랐랄]|미달=부족
        넘[치쳐친쳤]|오버=초과
        빼[고면놓]=제외
        """);
    private static final Pattern LOSING = Pattern.compile("(?:빼|뺐|뺀|뺄).*");
    private static final Set<String> WEIGHED = Set.of("체중", "몸무게", "체지방", "무게");

    /** 앞의 넷은 말 자체에 부정이나 부족이 들어 있어 다른 개념보다 먼저 본다. */
    private static final Map<Concept, String> LACKING = ordered(Concept.UNBOOKED, "미예약", Concept.PLATEAU, "정체",
        Concept.INACTIVE, "미운동", Concept.DEFICIT, "적자");
    private static final Map<Concept, String> PLAIN = ordered(Concept.PT, "피티", Concept.REMAINING, "잔여",
        Concept.SCHEDULE, "일정", Concept.WORKOUT, "운동", Concept.ATTENDANCE, "출석", Concept.BENCH, "벤치프레스",
        Concept.TREND, "추이", Concept.ENERGY, "칼로리", Concept.PROTEIN, "단백질", Concept.TARGET, "목표",
        Concept.BODY, "체중", Concept.GUIDE, "방법");

    private static final Pattern DENIED = Pattern.compile("(안|못)(?!녕|내|정|전|쪽|경|심|부|과|방|주|타)([가-힣]+)");
    /** "-지 않은"의 뒤쪽. 앞의 용언을 부정한다. */
    private static final Pattern DENIES_BEFORE = Pattern.compile("(않|못[하했한할해])[가-힣]*");

    private static final Set<String> SUBJECTS = words("피티 레슨 수업 세션 퍼스널트레이닝 일정 스케줄 예약 약속 이용권 횟수 회차 잔여 잔량 소진 차감"
        + " 미예약 무예약 노쇼 결석 출석 참석 출석률 참석률 불참 참여 참여율 미출석 미참여 미방문 방문 운동 훈련 헬스 미운동 벤치 벤치프레스 스쿼트"
        + " 데드리프트 중량 무게 근력 볼륨 정체 정체기 제자리 식단 식사 섭취 영양 단백질 칼로리 열량 에너지 적자 체성분 인바디 체중 몸무게 체지방"
        + " 체지방률 골격근량 근육량 감량 증량 사용법 방법 가이드 도움말");
    private static final Set<String> PEOPLE = words("회원 이회원 그회원 이사람");
    private static final Set<String> PERIODS = words("오늘 이번주 다음주 이번달 이달 지난달 저번달 주간 월간 이주 이주일 보름 십사일 세달 삼개월"
        + " 월요일 화요일 수요일 목요일 금요일 토요일 일요일 그때");
    /** 앞뒤 문장이 이미 이어져 있음을 드러내는 말. */
    private static final Set<String> JOINS = words("그리고 또 그럼 그러면 또는 말고 제외 비교 하고 랑 이랑 부터 까지");

    /** 비어 있으면 읽지 못한 것이다. continues 는 앞에서 답한 주제가 있어 기간만 말해도 되는지다. */
    static List<String> project(String question, boolean continues) {
        if (question == null || question.length() > LONGEST || VOCABULARY.isEmpty()
            || CoachQuestionBoundary.outside(question)) return List.of();
        question = question.replaceAll("빼고 *있", "감량 있").replaceAll("챙기지 *않[은는았아]*", "안 채우다")
            .replaceAll("옮겨줘야", "변경");
        // 웃음과 울음은 뜻이 없다. NFKC 가 첫가끝 자모로 바꾸기 전에 지운다.
        String text = Normalizer.normalize(question.replaceAll("[ㅋㅎㅠㅜ]+", " "), Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT).replaceAll("\\p{Cf}+", "").replace("%", "퍼센트").replace('。', '.');
        if (RANGE.matcher(text).find()) return List.of();
        // "쉬었다는데"의 는데를 CoachTerms 가 "늘다"로 읽는다. 전해 들었다는 뜻만 있는 어미라 빼도 된다.
        text = HEARSAY.matcher(text).replaceAll("$1는데").replaceAll("한다(?:는데|던데)", "하는데")
            .replaceAll("된다(?:는데|던데)", "되는데").replaceAll("는다(?:는데|던데)", "는데");
        // "그 다음에"는 순서이고 "다음 주"의 다음이 아니다.
        text = text.replaceAll("(?<![가-힣])그 ?다음(?:에는?|엔|으로는?)(?![가-힣])", "그리고");

        List<String[]> sentences = new ArrayList<>();
        List<String> stops = new ArrayList<>();
        Matcher matcher = SENTENCE.matcher(text);
        while (matcher.find()) {
            String said = matcher.group(1).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
            if (said.isEmpty()) continue;
            sentences.add(said.split(" "));
            stops.add(matcher.group(2));
        }
        List<String> all = new ArrayList<>();
        for (int i = 0; i < sentences.size(); i++) {
            List<String> read = sentence(sentences.get(i), stops.get(i), i == sentences.size() - 1);
            if (read == null) return List.of();
            // 문장부호로만 나눈 두 질문이 한 질문으로 읽히지 않게 한다. 한쪽에 주제가 없으면 넣지 않는다.
            if (about(all) && about(read) && !JOINS.contains(all.getLast()) && !JOINS.contains(read.getFirst())) all.add("그리고");
            all.addAll(read);
        }
        boolean asks = about(all) || continues && all.stream().anyMatch(PERIODS::contains);
        // 마지막으로 한 번 더 본다. 목록에 없는 말은 어떤 길로도 나가지 않는다.
        return asks && all.size() <= MAX_TERMS && VOCABULARY.containsAll(all) ? List.copyOf(all) : List.of();
    }

    private static boolean about(List<String> terms) {
        return terms.stream().anyMatch(SUBJECTS::contains);
    }

    /** 문장 하나를 말한 순서대로 적는다. 뺄 수 없는 모르는 말이 있으면 null. */
    private static List<String> sentence(String[] words, String stop, boolean last) {
        int asked = 0; // 이 앞은 사정이다.
        for (int i = 0; i < words.length - (last ? 1 : 0); i++) {
            if (LINKED.matcher(words[i]).find()) asked = i + 1;
        }
        if (!last && !stop.contains("?") && PREDICATE.matcher(words[words.length - 1]).find()) asked = words.length;

        List<String> all = new ArrayList<>();
        int previous = 0;       // 바로 앞 말을 적기 시작한 자리
        boolean dropped = true; // 바로 앞 말을 뺐는지
        boolean aside = false;  // 뺀 이름씨를 설명하는 중인지. "기분이 안 좋아서"의 "안 좋아서"를 운동 이야기로 적지 않는다.
        for (int at = 0; at < words.length;) {
            int end = Math.min(words.length, at + SPAN);
            for (int i = at; aside && i < end; i++) {
                if (LINKED.matcher(words[i]).find()) end = i + 1;
            }
            List<String> read = List.of();
            while (end > at && (read = known(words, at, end)).isEmpty()) end--;
            if (!read.isEmpty()) {
                if (aside && read.stream().noneMatch(term -> SUBJECTS.contains(term) || PERIODS.contains(term)
                    || PEOPLE.contains(term))) {
                    aside = !LINKED.matcher(words[end - 1]).find();
                    dropped = true;
                    at = end;
                    continue;
                }
                aside = false;
                previous = all.size();
                all.addAll(read);
                dropped = false;
                at = end;
                continue;
            }
            String word = words[at];
            boolean more = at + 1 < words.length;
            if (more && (word.equals("안") || word.equals("못"))) {
                words[at + 1] = word + words[at + 1];
                at++;
                continue;
            }
            Matcher denies = DENIES_BEFORE.matcher(word);
            if (at > 0 && words[at - 1].matches(".*지[는를도가]?") && denies.matches()) {
                if (!aside) {
                    all.add(dropped ? all.size() : previous, denies.group(1).equals("않") ? "안" : "못");
                    if (dropped) all.add("하다");
                    dropped = false;
                } else if (LINKED.matcher(word).find()) {
                    aside = false;
                }
                at++;
                continue;
            }
            List<String> meant = unknown(word, all, more ? known(words, at + 1, at + 2) : List.of(), at < asked);
            if (meant == null) return null;
            boolean linked = LINKED.matcher(word).find();
            if (aside && !about(meant)) meant = List.of();
            else if (!meant.isEmpty()) aside = false;
            if (meant.isEmpty() && at < asked && !FILLER.matcher(word).matches() && !PREDICATE.matcher(word).find()) aside = true;
            if (linked) aside = false;
            previous = all.size();
            all.addAll(meant);
            dropped = meant.isEmpty();
            at++;
        }
        return all;
    }

    private static List<String> known(String[] words, int from, int to) {
        return CoachLexemes.read(String.join(" ", Arrays.copyOfRange(words, from, to)));
    }

    /** CoachLexemes 가 읽지 못한 어절 하나. 적을 낱말이 없고 빼도 되면 비어 있고, 뺄 수 없으면 null. next 는 다음 어절의 낱말이다. */
    private static List<String> unknown(String word, List<String> before, List<String> next, boolean background) {
        if (FILLER.matcher(word).matches()) return List.of();
        if (word.equals("다")) return List.of("모두");
        // "체중 빼고 있어"는 감량이고 "체중 빼고 알려줘"는 제외다.
        if (LOSING.matcher(word).matches() && !before.isEmpty() && WEIGHED.contains(before.getLast())
            && (!word.matches("빼[고면]") || next.contains("있다"))) return List.of("감량");
        List<String> meant = meaning(word);
        if (meant != null) return meant;
        // 숫자와 로마자는 전화번호, 주소, 측정값, 날짜일 수 있고, 빼면 "3회 이상" 같은 조건도 사라진다.
        if (!HANGUL.matcher(word).matches() || OTHER_TIME.matcher(word).find() || NUMERAL.matcher(word).matches()
            || NEEDS_OPERAND.matcher(word).find()) return null;
        if (PREDICATE.matcher(word).find()) return List.of();
        // 남은 것은 모르는 이름씨나 꾸미는 말이다. 묻는 말에 있거나 회원이나 주제 앞에 있으면 누구의 무엇인지를 정한다.
        boolean narrows = next.stream().limit(1).anyMatch(term -> SUBJECTS.contains(term) || PEOPLE.contains(term));
        return background && !narrows && !NAME.matcher(word).matches() ? List.of() : null;
    }

    /** 입말이나 개념으로 읽은 낱말. 뜻을 모르면 null. */
    private static List<String> meaning(String word) {
        List<String> meant = lookUp(word);
        if (meant != null) return meant;
        if (NAME.matcher(word).matches() && !PREDICATE.matcher(word).find()) {
            return null; // 이름 안의 글자를 개념으로 읽지 않는다.
        }
        Set<Concept> concepts = CoachIntent.read(word, false, null, null).concepts();
        String lacking = LACKING.entrySet().stream().filter(each -> concepts.contains(each.getKey())).map(Map.Entry::getValue)
            .findFirst().orElse(null);
        if (lacking != null) return marked(List.of(lacking), word);
        Matcher denied = DENIED.matcher(word);
        if (denied.matches()) {
            String rest = denied.group(2);
            List<String> known = CoachLexemes.read(rest);
            if (known.isEmpty()) known = meaning(rest);
            if (known == null && PREDICATE.matcher(rest).find()) known = List.of("하다");
            if (known == null) return null;
            List<String> all = new ArrayList<>(List.of(denied.group(1)));
            all.addAll(known);
            return all;
        }
        // 한 어절에 개념이 둘이면 어느 것이 먼저인지 알 수 없다.
        return concepts.size() == 1 ? marked(List.of(PLAIN.get(concepts.iterator().next())), word) : null;
    }

    private static List<String> lookUp(String word) {
        for (Map<Pattern, List<String>> meanings : List.of(NOUNS, VERBS)) {
            for (Map.Entry<Pattern, List<String>> each : meanings.entrySet()) {
                if (each.getKey().matcher(word).matches()) return marked(each.getValue(), word);
            }
        }
        return null;
    }

    /** 비교와 범위의 조사는 낱말로 남긴다. */
    private static List<String> marked(List<String> terms, String word) {
        Matcher mark = MARK.matcher(word);
        if (!mark.find()) return terms;
        List<String> all = new ArrayList<>(terms);
        all.add(mark.group(1));
        return all;
    }

    private static Map<Pattern, List<String>> meanings(String tail, String lines) {
        Map<Pattern, List<String>> all = new LinkedHashMap<>();
        lines.lines().filter(line -> !line.isBlank()).map(line -> line.strip().split("=")).forEach(parts ->
            all.put(Pattern.compile("(?:" + parts[0] + ")" + tail), List.of(parts[1].split(" "))));
        return all;
    }

    private static Map<Concept, String> ordered(Object... pairs) {
        Map<Concept, String> all = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) all.put((Concept) pairs[i], (String) pairs[i + 1]);
        return all;
    }

    private static Set<String> words(String all) {
        return Set.of(all.split(" "));
    }

    /** 목록이 없으면 아무것도 내보내지 않는다. */
    private static Set<String> vocabulary() {
        try (var in = CoachFirstPlanner.class.getResourceAsStream("/coach_terms.txt")) {
            if (in == null) return Set.of();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\uFEFF", "").lines().map(String::strip)
                .filter(line -> !line.isEmpty()).collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            return Set.of();
        }
    }
}
