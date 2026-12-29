package com.fitcore.api.domain.trainer.inquiry;

import static java.util.Map.entry;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fitcore.api.domain.trainer.inquiry.CoachDocs.Section;

/**
 * CoachDocs 의 절 가운데 질문에 맞는 하나를 찾는다. 모델, 네트워크, 회원 데이터, 로그를 쓰지 않는다.
 *
 * <p>질문의 말이 하나도 빠짐없이 그 절에 있고, 절의 주제이며, 절이 알려 주는 일을 물었을 때만 답한다. 처음 보는 말(이름, 제품,
 * 다른 기능)이 하나라도 있거나 두 절이 똑같이 맞으면 고르지 않는다. 답을 놓칠 수는 있어도 근거 없는 답은 나오지 않는다.
 */
final class CoachDocSearch {
    /** @param section 근거가 된 절. 없거나 하나로 정하지 못했으면 null. @param others 함께 맞은 다른 절 */
    record Result(Section section, List<Section> others) {
    }

    private static final int IN_TITLE = 6;
    private static final int IN_TEXT = 2;
    private static final int MAX_WORD = 30;
    private static final String MEMBER = "회원";
    private static final String TROUBLE = "해결";

    /** 같은 뜻으로 쓰는 말. 문서와 질문에 똑같이 적용한다. */
    private static final Map<String, Pattern> SAME = compile(Map.ofEntries(
        entry("식단", "음식|식사|밥"), entry("음성", "말로|말하\\S*|말해\\S*|목소리|마이크|녹음"),
        entry("칼로리", "열량|kcal"), entry("무게", "중량"), entry("체중", "몸무게"), entry("체성분", "인바디|inbody"),
        entry("골격근량", "골격근|근육량"), entry("변화", "추세|추이|변동"), entry("캘린더", "달력"), entry("단추", "버튼"),
        entry(MEMBER, "(?:회원|고객|수강생)(?:님|들|님들)?"),
        entry("지난", "어제|그제|그저께"), entry("이후", "내일|모레|미래"),
        entry("기록", "입력|작성|기입|등록|추가|적(?:는|기|고|어|어요|으면|으려면|을)|남[기긴길겨겼]\\S*|넣\\S*"),
        entry("수정", "변경|편집|고[치친칠쳐]\\S*|바[꾸꾼꿀꿔]\\S*"), entry("삭제", "제거|지[우운울워웠]\\S*"),
        entry("설정", "정하\\S*|정해\\S*|정할\\S*|정한|세[우울워]\\S*"), entry("질문", "문의|묻\\S*|물어\\S*")));

    private static final String DO = "(?:하|되)(?:려면|려고|는지|나요|는데|거나|는|고|면|기|지|게|다|세요|죠)"
        + "|(?:해|돼)(?:요|서|야|도|줘|줘요|주세요)?|(?:했|됐)(?:어요|어|는데|던|나요|다)|(?:합|됩)니(?:다|까)"
        + "|(?:한|할|된|될)(?:가요|까요)?|함|됨";
    private static final Pattern ENDING = Pattern.compile("(.{2,}?)(?:" + DO
        + "|으로|로|에서|에게|께|한테|까지|부터|마다|이랑|랑|이나|나|은|는|이|가|을|를|의|도|만|과|와|에|요|예요|이에요|인가요"
        + "|방법|순서|절차|사용법)");

    /** 묻는 방식이나 보는 일을 나타낼 뿐 무엇에 대한 질문인지 알려 주지 않는 말. */
    private static final Pattern FILLER = Pattern.compile("(?:" + DO + ")"
        + "|어떻게|어디(?:서|에서|에|로)?|어떤|방법|순서|절차|사용|사용법|이용|이용법|쓰는|쓰기|쓰려면|쓸|써요|이유|가능|궁금|왜|법|수|것|거|때"
        + "|좀|혹시|그냥|먹은|안|못|않\\S*|저|제|내|나|저는|나는|제가|내가|본인|화면|메뉴|기능|앱|뭐|무엇|몇|번"
        + "|확인|조회|열람|보(?:는|려면|려고|고|기|면|나요|여요)|봐(?:요|야)?|볼|(?:보여|알려|가르쳐)(?:줘|줘요|주세요)"
        + "|있(?:나요|어요|어|는지|는|을까요|습니까)|없(?:나요|어요|어|는지|는|습니까)|싶(?:어요|어|은데)"
        + "|오늘|이번|이번주|주|금주|최근|요즘|눌[러렀린]\\S*|누[르를]\\S*|빠[지져졌진]\\S*|안[돼되될]\\S*|실패|오류|에러");

    /** 방법이나 되는지를 묻는 말. 없으면 값을 묻거나 대신 해 달라는 말인지 따진다. */
    private static final Pattern HOW = Pattern.compile("어떻게(?! ?(?:돼|되))|어디|방법|순서|절차|사용법|이용법|이유|왜|려면|가능"
        + "|[는할] ?법(?![가-힣])|수 ?[있없]");
    private static final Pattern WHETHER = Pattern.compile("수 ?[있없]|가능|(?:하|되)(?:나요|는지)|(?:합|됩)니까");
    /** 값, 특정 기간, 대신 해 달라는 말. 사용법으로 답할 수 없다. */
    private static final Pattern REQUESTED = Pattern.compile("줘|주세요|줄래|얼마|뭐|무엇|언제|누가|누구|몇|어때|어떻게 ?(?:돼|되)"
        + "|[있없했됐](?:나요|어(?!야)|니|습니까)|오늘|어제|내일|이번|지난(?! ?날짜)|최근|요즘|금주");
    /** 몸이나 먹는 법에 대한 조언. 영양제 코치에게 묻는 방법을 물었을 때만 넘어간다. */
    private static final Pattern ADVICE = Pattern.compile("먹어도|먹으면|먹어야|(?:먹는|복용|조합) ?(?:법|방법|양|량|시간|순서|하|해)"
        + "|효과|효능|적정|적당|부족|과다|치료|진단|감량|증량|다이어트");
    private static final Pattern ASKING = Pattern.compile("질문|묻|물어");
    private static final Pattern FAILING =
        Pattern.compile("안 ?(?:돼|되|된|될|됨|눌)|못 ?[하해했]|지 ?않(?:아|는)|빠[져졌지]|실패|오류|에러|해결");
    /** "적어 보다", "물어보다"의 보다는 보는 일이 아니다. */
    private static final Pattern VIEWING = Pattern.compile(
        "(?<![어아해] ?)(?:보(?:는|려|고|기|면|나|여)|봐|볼)|확인|조회|열람|어디에? ?있");

    /**
     * 질문이 방법을 묻는 일. "기록한 식단"처럼 이미 한 일을 꾸미는 말은 뺀다. 공유와 만들기는 어느 절도 다루지 않으므로 이 말이
     * 있으면 답하지 않는다.
     */
    private static final Map<String, Pattern> ACTIONS = compile(Map.ofEntries(
        entry("기록", "(?:기록|입력|작성|기입|등록|추가)(?:하|할|해|되|돼| ?방법| ?법|$)|적(?:는|으려|어)|남[길겨]|남기(?!고)|넣"),
        entry("저장", "저장(?!한|했|된)"), entry("수정", "수정(?!한|했|된)|변경|편집|고[치칠쳐]|바[꾸꿀꿔]"),
        entry("삭제", "삭제|제거|지[우울워]"),
        // 수정하다, 측정하다의 정하다는 정하는 일이 아니다.
        entry("설정", "설정|(?<![수측지조결일])정[하해할]|세[우울워]"),
        entry("질문", "질문|문의|묻|물어"), entry("계산", "계산"), entry("반영", "반영"), entry("추천", "추천"),
        entry("공유", "공유(?!한|된)|보내|전송"), entry("만들기", "만[드들]|생성"),
        entry("확인", VIEWING.pattern()), entry(TROUBLE, FAILING.pattern())));

    /** 하지 않는 일을 적은 제한. 되는지나 왜 안 되는지를 물었을 때만 근거가 된다. */
    private static final Pattern NOT_DONE = Pattern.compile("지 않아요|수 없어요");
    /** 회원이 직접 하는 일을 물은 말. "회원 식단"처럼 남의 기록을 말하면 본인 화면의 설명으로 답하지 않는다. */
    private static final Pattern MEMBER_ACTS =
        Pattern.compile("(?:회원|고객|수강생)(?:님|들|님들)?(?:이|은|도|가)(?![가-힣])");
    /** 자기 기록을 물은 말. 회원의 기록을 보는 설명으로 답하지 않는다. */
    private static final Pattern MINE = Pattern.compile("(?<![가-힣])(?:내|제|나의|저의|본인)(?![가-힣])");

    private CoachDocSearch() {
    }

    /** visible 은 권한과 기능 플래그로 이미 거른 절이어야 한다. */
    static Result find(String question, List<Section> visible) {
        String text = normalize(question);
        boolean how = HOW.matcher(text).find();
        if (!how && REQUESTED.matcher(text).find()
            || ADVICE.matcher(text).find() && !ASKING.matcher(text).find()
            || words(text).anyMatch(word -> word.length() > MAX_WORD)) {
            return new Result(null, List.of());
        }
        Set<String> actions = ACTIONS.entrySet().stream().filter(action -> action.getValue().matcher(text).find())
            .map(Map.Entry::getKey).collect(Collectors.toSet());
        boolean memberActs = how && MEMBER_ACTS.matcher(text).find() && !actions.contains("확인");
        boolean whether = WHETHER.matcher(text).find();
        boolean mine = MINE.matcher(text).find();

        record Hit(Section section, int score, int words) {
        }
        List<Hit> hits = new ArrayList<>();
        for (Section section : visible) {
            if (mine && section.title().contains(MEMBER)) continue;
            Set<String> asked = asked(text, section, actions, memberActs, whether);
            if (asked.isEmpty()) continue;
            Set<String> title = title(section);
            long matched = asked.stream().filter(title::contains).count();
            hits.add(new Hit(section,
                (int) (matched * (IN_TITLE + 1) + (asked.size() - matched) * IN_TEXT) - title.size(), asked.size()));
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        List<Section> found = hits.stream().map(Hit::section).toList();
        // 주제만 말했거나 두 절이 똑같이 맞으면 하나로 정하지 않는다.
        boolean unclear = found.isEmpty() || found.size() > 1
            && (hits.get(0).score() == hits.get(1).score() || actions.isEmpty() && hits.getFirst().words() == 1);
        return unclear ? new Result(null, found) : new Result(found.getFirst(), found.subList(1, found.size()));
    }

    /** 이 절이 질문을 모두 다루면 질문의 말, 아니면 빈 집합. */
    private static Set<String> asked(String text, Section section, Set<String> actions, boolean memberActs,
                                     boolean whether) {
        if (!section.actions().containsAll(actions)
            || section.actions().contains(TROUBLE) != actions.contains(TROUBLE)) return Set.of();
        Set<String> evidence = evidence(section, whether);
        Set<String> asked = new LinkedHashSet<>();
        for (String word : words(text).toList()) {
            Set<String> forms = forms(word);
            if (forms.stream().anyMatch(form -> FILLER.matcher(form).matches())) continue;
            Collection<String> found = found(forms, evidence);
            if (found.isEmpty()) {
                if (memberActs && forms.stream().anyMatch(form -> MEMBER.equals(same(form)))) continue;
                return Set.of();
            }
            asked.addAll(found);
        }
        boolean other = !whether && !Collections.disjoint(asked, section.others());
        return !other && section.topics().stream().anyMatch(asked::containsAll) ? asked : Set.of();
    }

    /** 제목, 조건, 순서, 주제어의 말. 하지 않는 일을 적은 문장의 말은 되는지를 물었을 때만 더한다. */
    private static Set<String> evidence(Section section, boolean whether) {
        Stream<String> limits = Stream.of(section.limitations().split("(?<=\\.) "))
            .filter(sentence -> whether || !NOT_DONE.matcher(sentence).find());
        Set<String> evidence = new HashSet<>();
        section.topics().forEach(evidence::addAll);
        Stream.of(Stream.of(section.title(), section.conditions()), section.steps().stream(), limits)
            .flatMap(each -> each).flatMap(paragraph -> words(normalize(paragraph)))
            .map(word -> base(forms(word))).filter(word -> word.length() > 1)
            .forEach(evidence::add);
        return evidence;
    }

    private static Set<String> title(Section section) {
        return words(normalize(section.title())).map(CoachDocSearch::forms)
            .filter(forms -> forms.stream().noneMatch(form -> FILLER.matcher(form).matches()))
            .map(CoachDocSearch::base).collect(Collectors.toSet());
    }

    /** 문서와 질문에서 똑같이 비교하는 형태. 정해 둔 같은 뜻의 말이 있으면 그 말, 없으면 붙은 말을 모두 뗀 말이다. */
    private static String base(Set<String> forms) {
        return forms.stream().map(CoachDocSearch::same).filter(SAME::containsKey).findFirst()
            .orElseGet(() -> List.copyOf(forms).getLast());
    }

    /** 문서에 있는 말. 붙여 쓴 말(식단기록)은 남는 글자 없이 나뉠 때만 인정한다. */
    private static Collection<String> found(Set<String> forms, Set<String> evidence) {
        if (evidence.contains(base(forms))) return Set.of(base(forms));
        for (String form : forms) {
            List<String> pieces = split(form, evidence);
            if (!pieces.isEmpty()) return pieces;
        }
        return Set.of();
    }

    private static List<String> split(String word, Set<String> evidence) {
        List<List<String>> upTo = new ArrayList<>(Collections.nCopies(word.length() + 1, null));
        upTo.set(0, List.of());
        for (int end = 2; end <= word.length(); end++) {
            for (int start = 0; start <= end - 2 && upTo.get(end) == null; start++) {
                String piece = same(word.substring(start, end));
                if (upTo.get(start) != null && evidence.contains(piece)) {
                    List<String> pieces = new ArrayList<>(upTo.get(start));
                    pieces.add(piece);
                    upTo.set(end, pieces);
                }
            }
        }
        return upTo.getLast() == null ? List.of() : upTo.getLast();
    }

    private static String same(String word) {
        return SAME.entrySet().stream().filter(same -> same.getValue().matcher(word).matches())
            .map(Map.Entry::getKey).findFirst().orElse(word);
    }

    /** 원래 말과, 뒤에 붙은 말을 한 겹씩 뗀 형태. */
    private static Set<String> forms(String word) {
        Set<String> forms = new LinkedHashSet<>();
        String form = word;
        while (forms.add(form)) {
            Matcher ending = ENDING.matcher(form);
            if (ending.matches()) form = ending.group(1);
        }
        return forms;
    }

    private static Stream<String> words(String text) {
        return Stream.of(text.split("[^\\p{L}\\p{N}]+")).filter(word -> !word.isEmpty());
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("[\\p{Cf}]", "").replaceAll("\\s+", " ").replaceAll("[ ?!.~]+$", "").strip()
            .replaceAll("quick ?log|퀵 로그", "퀵로그")
            .replaceAll("(보여|알려|가르쳐) (?=줘|주세요)", "$1")
            .replaceAll("(?<=[는할])법(?![가-힣])", " 법");
    }

    private static Map<String, Pattern> compile(Map<String, String> patterns) {
        return patterns.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, each -> Pattern.compile(each.getValue())));
    }
}
