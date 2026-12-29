package com.fitcore.api.domain.trainer.inquiry;

import static com.fitcore.api.domain.trainer.inquiry.CoachDocsQuery.Term.*;

import java.text.Normalizer;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 안내에 없는 낱말로 물어 찾지 못한 사용법 질문을, 같은 뜻을 설명하는 안내의 제목으로 바꾼다. 답이나 출처는 만들지 않는다. 그 제목으로
 * 다시 물어야 하고, 역할과 기능 플래그는 그때 CoachHelpTools 가 확인한다. 모델, 네트워크, 회원 데이터, 로그를 쓰지 않는다.
 *
 * <p>방법이나 근거를 물었고, 질문의 말이 하나도 빠짐없이 아래의 뜻(Term)이나 묻는 말이며, 그 뜻을 모두 다루는 안내가 하나뿐일 때만
 * 바꾼다. 이름, 기간, 값, 대신 해 달라는 말, 처음 보는 기능은 모르는 말로 남아 null 이 된다.
 */
final class CoachDocsQuery {
    /** CoachHelpTools 가 검색하는 길이. 이보다 길면 줄여 달라는 답을 그대로 둔다. */
    private static final int MAX_LENGTH = 200;

    private static final String PEOPLE = "(?:회원|고객|수강생)(?:님|분)?들?";
    /** 동사 뒤에 붙는 말. "했어요?"처럼 이미 한 일이나 "해 줘"처럼 시키는 말은 넣지 않는다. */
    private static final String END = "(?:으려면|려면|으려고|려고|으면|면|는지|는데|는|나요|기|고|지|어야|어서|어요|어|아서|아요|아|야|서|요)?";
    private static final String DO = "(?:(?:하|되)(?:려면|려고|는지|는데|는|나요|거나|고|면|기|지|게)|(?:해|돼)(?:야|서|요)?"
        + "|[했됐](?:는데|으면)|한(?!테)|할|된|될)";
    private static final String PARTICLE = "(?:(?:으로|로|에서|에게|한테|은|는|이|가|을|를|의|도|만|과|와|에)(?![가-힣]))?";

    /** 안내가 다루는 뜻. 앞에 있는 것부터 읽는다. */
    enum Term {
        SHARED("(?:" + PEOPLE + "(?:이|가) ?)?공유(?:한|된|받은|해 ?준| ?중인|(?= ?(?:기록|식단|운동|루틴)))"),
        /** 회원이 하는 일을 물은 말. */
        MEMBER_ACTS(PEOPLE + "(?:은|이|도|가)(?![가-힣])"),
        MEMBER(PEOPLE), SHARE("공유"), START("시작"),
        JOIN_CODE("(?:참여|가입) ?코드"), CODE("코드"), INVITE("초대"), ISSUE("재?발급|생성|만[들드]" + END),
        SEND("보내" + END + "|보낼|전달|전송"),
        APPLICATION("가입 ?신청|신청|(?:가입|연결) ?요청"), REGISTER("등록|추가|가입|받(?:으려면|는|기|을)"),
        APPROVE("승인|수락"), REJECT("거절|거부|반려"), WAITING("대기(?: ?중인?)?"),
        LESSON("pt|피티|레슨|수업|세션"), DONE("완료|출석"), ABSENT("불참|노쇼|결석"),
        NOT_CAME("안 ?(?:온|나온|오면|나오면|왔는데|나왔는데)|못 ?(?:온|나온)|빠진"), ENDED("끝(?:난|나면|나고|났는데)"),
        MARK("처리|표시|체크"), PRESS("(?:누르|눌러)" + END + "|눌렀는데"), COUNT("횟수|회차"), DEDUCT("차감|깎(?:이|여)" + END),
        WRONG("잘못|실수로?|틀린"), CORRECT("정정|수정|(?:바로 ?잡|고[치쳐])" + END + "|고칠"),
        CHANGE("변경|바[꾸꿔]" + END + "|바꿀"), CANCEL("취소|되돌[리려]" + END + "|되돌릴"),
        COMMENT("코멘트|댓글|피드백"), REPLY("답글"),
        WRITE("작성|남[기겨]" + END + "|남길|다(?:는|나요)|달(?:려면|려고|아요?|아서|기|고|면|지|(?= ?수))|쓰" + END
            + "|써요?|쓸|적(?:으려면|는|기|어요?|을)"),
        HELPER("(?:코치 ?)?도우미|코치 ?비서"), COACH("코치"), ANSWER("답변|대답|답(?=은|이|을|의|에| |$)"),
        QUESTION("질문|물어 ?(?:보(?:려면|는|기|면|나요)|볼|봐요?)|물어요?|묻(?:는|기|고|나요)"),
        EVIDENCE("근거|출처|(?:참고 ?)?자료"), BASIS("기준"),
        SUPPLEMENT("영양제|보충제"), NUTRIENT("단백질|탄수화물|지방|당류|나트륨|식이섬유|영양"), CALORIE("칼로리|열량|kcal"),
        TARGET("목표(?:치|량|값)?"), NUMBER("숫자|수치|값"), CALCULATE("계산|산출"),
        RECOMMEND("추천"), WEIGHT("무게|중량"), DECIDER("ai|인공지능|누가"), REFLECT("반영"),
        DECIDE("결정|설정|정(?:하|해[지져]?)" + END + "|정해진|정[할한]"),
        RECORD("기록"), DIET("(?:먹은 ?)?(?:식단|음식|식사)"), WORKOUT("운동"), ROUTINE("루틴"),
        VIEW("보(?:려면|려고|는지|는|기|고|면|나요)|봐(?:요|야)?(?! ?[주줘])|볼|확인|조회|어디에? ?있(?:어요?|나요|는지)");

        private final String words;

        Term(String words) {
            this.words = words;
        }
    }

    /** 무엇에 대한 질문인지 알려 주지 않는 말. 한 글자처럼 짧은 말은 이름의 일부일 수 있어 낱말이 끝날 때만 읽는다. */
    private static final String FILLER = "(?:어떻게|어디(?:서|에서|에|로)?|어느 ?(?:화면|메뉴|곳)?|방법|순서|절차|사용법|화면|메뉴|기능|혹시"
        + "|무엇|무슨|어떤|궁금(?:해요?|합니다)?|(?:알려|가르쳐|설명해|보여) ?(?:줘요?|주세요|줄래요?))" + PARTICLE
        + "|(?:수(?= ?있)|있(?:어요?|나요|는지|을까요)|법[이은을]?|[것거건걸]|거[야죠]|거[예에]요|건가요|때|좀|뭘|뭐|뭐야|뭐예요|뭔가요"
        + "|뭐였지|뭐였더라|뭐더라|새|신규|해(?:요|야)?|하(?:려면|나요|는지|는|고|면|기|죠)|돼요?|되(?:나요|는지|는|죠)"
        + "|주(?:는|나요)|싶(?:어요?|은데요?)|야|예요|이에요|인가요)(?![가-힣])";

    private static final Pattern TOKEN = Pattern.compile(Stream.of(Term.values())
        .map(term -> "(" + term.words + ")(?: ?" + DO + ")?" + PARTICLE)
        .collect(Collectors.joining("|", "\\G ?(?:", "|" + FILLER + ")")));

    /**
     * 방법, 근거, 되는지를 묻는 말. "어떻게 돼"는 값을 묻는 말이라 뺀다. 이유는 회원이 왜 빠졌는지처럼 기록을 묻는 말일 수 있어 어디에도
     * 넣지 않는다.
     */
    private static final Pattern ASKS = Pattern.compile("어떻게(?! ?(?:돼|되(?!돌)))|어디|어느|방법|순서|절차|사용법|려면|[는할] ?법"
        + "|근거|기준|출처|자료|수 ?있|누가|는 ?(?:거|건)|(?:하|되|지)(?:나요|는지)|면 .*돼요?$");

    /** needs 의 묶음마다 하나는 물어야 하고, needs 와 also 밖의 뜻을 물었으면 이 안내가 다루지 않는 질문이다. */
    private record Rule(String title, List<Set<Term>> needs, Set<Term> also) {
        boolean explains(Set<Term> asked) {
            return needs.stream().allMatch(need -> need.stream().anyMatch(asked::contains))
                && asked.stream().allMatch(term -> also.contains(term) || needs.stream().anyMatch(need -> need.contains(term)));
        }
    }

    private static final String MEMBER_CODE = "참여 코드로 회원 초대하기";
    private static final String MEMBER_APPROVE = "회원 신청을 승인해 연결하거나 거절하기";
    private static final String LESSON_RECORD = "끝난 PT 수업을 완료나 불참으로 기록하기";
    private static final String LESSON_CORRECT = "PT 수업 기록 정정하기";
    private static final String SHARED_RECORDS = "회원이 공유한 기록 보기";
    private static final String SHARE_COMMENT = "공유한 기록에 코멘트 남기기";
    private static final String HELPER_ASK = "코치 도우미에게 사용법 묻기";

    private static final Set<Term> RECORDS = Set.of(RECORD, DIET, WORKOUT, ROUTINE);
    private static final Set<Term> MARKING = Set.of(MARK, RECORD, REGISTER, WRITE, PRESS);
    private static final Set<Term> LESSON_WORDS =
        Set.of(LESSON, MEMBER, MEMBER_ACTS, DONE, ABSENT, NOT_CAME, ENDED, MARK, RECORD, PRESS, COUNT);
    private static final Set<Term> UNDOING = Set.of(CORRECT, CANCEL);
    private static final Set<Term> CORRECTED = Set.of(LESSON, MEMBER, DONE, ABSENT, MARK, RECORD, PRESS, WRONG);

    private static final List<Rule> RULES = List.of(
        new Rule(MEMBER_CODE, List.of(Set.of(CODE, JOIN_CODE), Set.of(MEMBER), Set.of(INVITE, REGISTER)), Set.of(ISSUE, SEND)),
        new Rule(MEMBER_CODE, List.of(Set.of(JOIN_CODE), Set.of(ISSUE, SEND)), Set.of(MEMBER, INVITE, REGISTER)),
        new Rule(MEMBER_APPROVE, List.of(Set.of(APPLICATION), Set.of(APPROVE, REJECT, MARK)),
            Set.of(MEMBER, MEMBER_ACTS, WAITING, PRESS, VIEW)),
        new Rule(MEMBER_APPROVE, List.of(Set.of(APPROVE), Set.of(WAITING), Set.of(MEMBER, MEMBER_ACTS)),
            Set.of(APPLICATION, REJECT, MARK, PRESS, VIEW)),

        // 완료와 출석은 운동이나 루틴에도 쓰는 말이라 수업이라고 했을 때만 PT 수업의 결과로 본다.
        new Rule(LESSON_RECORD, List.of(Set.of(ABSENT), MARKING), LESSON_WORDS),
        new Rule(LESSON_RECORD, List.of(Set.of(DONE, NOT_CAME), Set.of(LESSON), MARKING), LESSON_WORDS),
        new Rule(LESSON_RECORD, List.of(Set.of(ABSENT), Set.of(DEDUCT)), LESSON_WORDS),
        new Rule(LESSON_RECORD, List.of(Set.of(DONE, NOT_CAME), Set.of(LESSON), Set.of(DEDUCT)), LESSON_WORDS),
        // "완료로 바꾸기"는 처음 기록하는 일일 수도 있어, 이미 남긴 결과라는 말이 있을 때만 정정으로 본다.
        new Rule(LESSON_CORRECT, List.of(Set.of(ABSENT), UNDOING), CORRECTED),
        new Rule(LESSON_CORRECT, List.of(Set.of(LESSON), Set.of(DONE), UNDOING), CORRECTED),
        new Rule(LESSON_CORRECT, List.of(Set.of(ABSENT), Set.of(CHANGE), Set.of(DONE, WRONG, MARK, RECORD)), CORRECTED),
        new Rule(LESSON_CORRECT, List.of(Set.of(LESSON), Set.of(DONE), Set.of(CHANGE), Set.of(WRONG, MARK, RECORD)),
            CORRECTED),
        new Rule(LESSON_CORRECT, List.of(Set.of(LESSON), Set.of(RECORD), Set.of(CORRECT, CHANGE)), CORRECTED),

        new Rule(SHARED_RECORDS, List.of(Set.of(SHARED), Set.of(VIEW)), with(RECORDS, MEMBER)),
        // 회원 화면의 순서는 트레이너에게 보이지 않는다. 회원이 무엇에 동의하고 공유해야 하는지는 이 안내의 이용 조건에 있다.
        new Rule(SHARED_RECORDS, List.of(Set.of(MEMBER_ACTS), Set.of(SHARE)), with(RECORDS, START)),
        new Rule(SHARE_COMMENT, List.of(Set.of(COMMENT), Set.of(WRITE, REGISTER)), with(RECORDS, SHARED, MEMBER, REPLY)),

        new Rule(HELPER_ASK, List.of(Set.of(HELPER), Set.of(EVIDENCE, BASIS, QUESTION)), Set.of(ANSWER, VIEW)),
        new Rule(section("supplement-ask"), List.of(Set.of(SUPPLEMENT), Set.of(EVIDENCE), Set.of(ANSWER, COACH, VIEW)),
            Set.of(QUESTION)),
        // "칼로리 기준"만으로는 얼마나 먹을지를 묻는 말일 수 있다.
        new Rule(section("nutrition-calories"), List.of(Set.of(CALORIE), Set.of(CALCULATE, EVIDENCE)),
            Set.of(DIET, DECIDER, BASIS, VIEW)),
        new Rule(section("nutrition-targets"), List.of(Set.of(TARGET), Set.of(NUTRIENT, CALORIE),
            Set.of(CORRECT, CHANGE, DECIDE)), Set.of(DIET, NUMBER)),
        new Rule(section("weight-next"), List.of(Set.of(RECOMMEND), Set.of(WEIGHT),
            Set.of(DECIDE, EVIDENCE, BASIS, CALCULATE, REFLECT)), Set.of(DECIDER, ROUTINE, WORKOUT, RECORD)));

    private CoachDocsQuery() {
    }

    /** 이 질문을 설명하는 안내의 제목. 하나로 정할 수 없으면 null. */
    static String title(String question) {
        String text = Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("\\p{Cf}", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        if (question.length() > MAX_LENGTH || !ASKS.matcher(text).find()) return null;
        Set<Term> asked = terms(text);
        List<String> titles = RULES.stream().filter(rule -> rule.explains(asked)).map(Rule::title).distinct().toList();
        return titles.size() == 1 ? titles.getFirst() : null;
    }

    /** 그 제목의 안내로 답했는지. 기능이 꺼져 있으면 제목으로 물어도 그 안내가 나오지 않는다. */
    static boolean answers(CoachToolResult result, String title) {
        return result != null && !result.sources().isEmpty() && result.answer().startsWith("'" + title + "' ");
    }

    static Set<String> titles() {
        return RULES.stream().map(Rule::title).collect(Collectors.toSet());
    }

    /** 질문의 뜻 전부. 모르는 말이 하나라도 있으면 비어 있다. */
    private static Set<Term> terms(String text) {
        Set<Term> terms = EnumSet.noneOf(Term.class);
        Matcher token = TOKEN.matcher(text);
        int end = 0;
        while (end < text.length() && token.find()) {
            for (Term term : Term.values()) {
                if (token.start(term.ordinal() + 1) >= 0) terms.add(term);
            }
            end = token.end();
        }
        return end == text.length() ? terms : Set.of();
    }

    private static Set<Term> with(Set<Term> terms, Term... more) {
        return Stream.concat(terms.stream(), Stream.of(more)).collect(Collectors.toUnmodifiableSet());
    }

    private static String section(String id) {
        return CoachDocs.ALL.stream().filter(section -> section.id().equals(id)).findFirst().orElseThrow().title();
    }
}
