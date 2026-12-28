package com.fitcore.api.domain.trainer.guide;

import static java.util.Map.entry;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 안내 문구에 있는 낱말만으로 찾는다. 모델, 네트워크, 회원 데이터, 로그를 쓰지 않는다.
 *
 * <p>질문의 주제어가 모두 한 안내에 있어야 그 안내를 돌려준다. 이름이나 처음 보는 말이 하나라도 있으면 비슷한 안내로
 * 추측하지 않고 비운다. 그래서 답을 놓칠 수는 있어도 근거 없는 답은 나오지 않는다.
 */
final class CoachGuideSearch {
    static final int MAX_RESULTS = 3;

    private static final int TITLE_SCORE = 3;
    private static final String MEMBER = "회원";
    /** 거의 모든 안내에 나오는 말. 제목에 있어도 이것만으로는 주제가 되지 않는다. */
    private static final Set<String> COMMON = Set.of(MEMBER, "트레이너", "운동", "식단", "기록", "루틴");

    /** 같은 뜻으로 묻는 말. 오른쪽 말은 안내 문구에 실제로 있어야 한다. */
    static final Map<String, String> SAME_WORD = Map.ofEntries(
        entry("회원님", MEMBER), entry("고객", MEMBER), entry("수강생", MEMBER),
        entry("댓글", "코멘트"), entry("피드백", "코멘트"),
        entry("예약", "일정"), entry("스케줄", "일정"),
        entry("추가", "등록"), entry("인원", "정원"), entry("거부", "거절"),
        entry("끊", "해제"),
        entry("지우", "삭제"), entry("지울", "삭제"), entry("지워", "삭제"),
        entry("수정", "변경"), entry("바꾸", "변경"), entry("바꿀", "변경"), entry("바꿔", "변경"),
        entry("고치", "변경"), entry("고칠", "변경"), entry("고쳐", "변경"),
        entry("보내", "보내기"), entry("보낼", "보내기"),
        entry("남기", "남기기"), entry("남길", "남기기"), entry("남겨", "남기기"), entry("작성", "남기기"),
        entry("만들", "발급"), entry("만드", "발급"),
        entry("잡", "제안"), entry("시간", "시각"),
        entry("노쇼", "불참"), entry("결석", "불참"), entry("세션", "수업"));

    private static final String DO = "(?:하|되)(?:려면|려고|는지|나요|는데|거나|는|고|면|기|지|게|다|세요|죠)"
        + "|(?:해|돼)(?:요|서|야|도|줘|줘요|주세요)?|(?:했|됐)(?:어요|어|는데|나요|다)|(?:합|됩)니(?:다|까)"
        + "|(?:한|할|된|될)(?:가요|까요)?|함|됨|받(?:는|기|고|으려면|아요)";
    private static final String PARTICLE =
        "으로|로|에서|에게|께|한테|까지|부터|이랑|랑|이나|나|은|는|이|가|을|를|의|도|만|과|와|에|요|예요|이에요|인가요";
    /** 뒤에 붙는 말을 한 겹 떼어 낸다. 두 글자는 남겨서 제한, 회의 같은 말을 자르지 않는다. */
    private static final Pattern ENDING =
        Pattern.compile("(.{2,}?)(?:" + DO + "|" + PARTICLE + "|방법|순서|절차|조건|제한)");
    private static final Pattern VERB_ENDING =
        Pattern.compile("(.+?)(?:기|는|고|면|으면|려면|으려면|려고|을|나요|어요|아요|요|야)?");

    /** 묻는 방식일 뿐 주제가 아닌 말. */
    private static final Pattern FILLER = Pattern.compile("(?:" + DO + ")"
        + "|어떻게|어디(?:서|에서|에|로)?|방법|순서|절차|조건|제한|사용|사용법|이유|필요|가능|궁금|법|수|것|거|때|새|좀|왜|안|못|저|제|내|나|저는|나는|제가|내가"
        + "|화면|메뉴|기능|확인|조회|있(?:나요|어요|어|는지|는|을까요|습니까)|없(?:나요|어요|어|는지|는|습니까)"
        + "|보(?:려면|려고|는|기|고|나요|여요|이나요)|봐(?:요|야)?|볼|(?:보여|알려|가르쳐)(?:줘|줘요|주세요)"
        + "|알(?:고|려면)|싶(?:어요|어|은데)|뭐(?:예요|야|죠)?|무엇");

    /** 특정 기간의 값. "지난 날짜"는 일정 안내에 있는 규칙이라 뺀다. */
    private static final Pattern PERIOD =
        Pattern.compile("오늘|어제|내일|모레|이번|지난(?! ?날짜)|다음|최근|요즘|금주|금일");
    /** 사용법을 묻는 말. 아래 두 가지보다 먼저 본다. */
    private static final Pattern HOW =
        Pattern.compile("어떻게(?! ?(?:돼|되))|어디|방법|순서|절차|조건|제한|사용법|이유|[는할] 법|수 [있없]|왜");
    /** 보여 달라, 대신 해 달라, 지금 있는지·했는지 묻는 말. 무엇에 대해서든 안내로 답할 수 없다. */
    private static final Pattern REQUESTED =
        Pattern.compile("줘|주세요|줄래|[있없했됐](?:나요|어(?![야지])|니|습니까)");
    /** 기록에 대해 물으면 값을 묻는 말. 기능에 대해 물으면 뜻이나 결과를 묻는 말이다. */
    private static final Pattern WHAT = Pattern.compile("뭐|무엇|어떻게 ?(?:돼|되)");
    private static final Pattern RECORD = Pattern.compile(
        "운동|식단|기록|루틴|일정|예약|스케줄|pt|횟수|수업|신청|알림|코멘트|댓글|피드백|별칭|통증|체성분|메모|날짜");
    private static final Pattern VIEWING = Pattern.compile("보(?:는|려|기|나|여)|봐|볼|확인|조회|어디에? ?있");
    /** 방법이 아니라 되는지, 왜 안 되는지 묻는 말. "하지 않아요"라는 제한이 그대로 답이 된다. */
    private static final Pattern WHETHER = Pattern.compile(
        "^(?!.*(?:어떻게(?! ?(?:돼|되))|어디|방법|순서|절차|[는할] 법|려면))"
            + ".*(?:(?:하|되)(?:나요|는지)|(?:합|됩)니까|돼|왜|이유|지 않)");
    /** 제한 가운데 하지 않는 일을 적은 문장. */
    private static final Pattern NOT_DONE = Pattern.compile("지 않아요");
    /** 제한 가운데 "해제하면"처럼 그 일을 한 뒤의 결과를 적은 문장. 여기 나온 말은 할 수 있는 일이 아니다. */
    private static final Pattern OUTCOME = Pattern.compile("^\\S+하면 ");
    /** 이보다 긴 낱말은 안내에 있는 말을 붙여 쓴 것으로 보지 않는다. */
    private static final int MAX_WORD = 30;

    private CoachGuideSearch() {
    }

    /** allowed 는 역할과 기능 플래그로 이미 거른 안내여야 한다. */
    static List<CoachGuide> find(String question, List<CoachGuide> allowed) {
        String text = normalize(question);
        if (asksForRecords(text) || words(text).anyMatch(word -> word.length() > MAX_WORD)) return List.of();

        List<Set<String>> topics = words(text).map(CoachGuideSearch::forms)
            .filter(forms -> forms.stream().noneMatch(form -> FILLER.matcher(form).matches()))
            .toList();
        record Hit(CoachGuide guide, int score) {
        }
        return allowed.stream()
            .map(guide -> new Hit(guide, score(topics, text, guide)))
            .filter(hit -> hit.score() > 0)
            .sorted(Comparator.comparingInt(Hit::score).reversed())
            .limit(MAX_RESULTS)
            .map(Hit::guide)
            .toList();
    }

    /** 사용법이 아니라 기록 값이나 특정 기간, 대신 처리해 달라는 요청. 안내 문구로는 답할 수 없다. */
    private static boolean asksForRecords(String text) {
        if (PERIOD.matcher(text).find()) return true;
        return !HOW.matcher(text).find() && (REQUESTED.matcher(text).find()
            || WHAT.matcher(text).find() && RECORD.matcher(text).find());
    }

    /** 근거가 부족하면 0. */
    private static int score(List<Set<String>> topics, String text, CoachGuide guide) {
        Set<String> title = vocabulary(Stream.of(guide.title()));
        Set<String> evidence = evidence(topics, text, guide);
        Set<String> found = new LinkedHashSet<>();
        for (Set<String> forms : topics) {
            List<String> pieces = forms.stream().map(form -> split(form, evidence))
                .filter(Objects::nonNull).findFirst().orElse(null);
            if (pieces == null) return 0;
            found.addAll(pieces);
        }
        boolean titled = found.stream().anyMatch(word -> title.contains(word) && !COMMON.contains(word));
        // 제목의 주제어가 없으면, 회원에 관한 말이 한 단계 안에 모두 있을 때만 근거로 본다.
        // 흔한 말뿐이면 보는 방법을 물었고 안내도 보는 일을 다룰 때만이다. 회원 루틴 보기는 루틴 보내기가 아니다.
        boolean sameStep = found.contains(MEMBER) && found.size() > 1
            && (!COMMON.containsAll(found)
                || VIEWING.matcher(text).find() && VIEWING.matcher(guide.title()).find())
            && Stream.concat(Stream.of(guide.title()), guide.steps().stream())
                .anyMatch(paragraph -> vocabulary(Stream.of(paragraph)).containsAll(found));
        return titled || sameStep
            ? found.stream().mapToInt(word -> title.contains(word) ? TITLE_SCORE : 1).sum() : 0;
    }

    /**
     * 제목, 조건, 순서의 말에 질문과 이어지는 제한 문장의 말만 더한다. 제한에는 하지 않는 일과 부작용도 적혀 있어서,
     * 그대로 다 쓰면 "알림 해제"에 알림까지 끝난다고 적힌 회원 연결 해제를 안내하게 된다.
     */
    private static Set<String> evidence(List<Set<String>> topics, String text, CoachGuide guide) {
        Set<String> evidence = new HashSet<>(vocabulary(
            Stream.concat(Stream.of(guide.title(), guide.conditions()), guide.steps().stream())));
        Set<String> asked = evidence.stream().filter(word -> word.length() > 1 && !COMMON.contains(word))
            .filter(word -> topics.stream().flatMap(Set::stream).anyMatch(form -> form.contains(word)))
            .collect(Collectors.toSet());
        boolean viewing = VIEWING.matcher(text).find();
        boolean whether = WHETHER.matcher(text).find();
        for (String sentence : guide.limitations().split("(?<=\\.) ")) {
            if (OUTCOME.matcher(sentence).find()) continue;
            Set<String> words = vocabulary(Stream.of(sentence));
            // "앱 안에서 알려요"는 알림이 보이는 곳을 적은 문장이라 보는 방법의 근거가 된다.
            boolean related = !Collections.disjoint(words, asked) || viewing && sentence.contains("앱 안에서");
            if (NOT_DONE.matcher(sentence).find() ? whether : related) evidence.addAll(words);
        }
        return evidence;
    }

    /** 붙은 말을 모두 떼어 낸 형태만 모은다. 같은 뜻의 말이 정해져 있으면 그 말로 바꾼다. */
    static Set<String> vocabulary(Stream<String> paragraphs) {
        return paragraphs.flatMap(paragraph -> words(normalize(paragraph)))
            .map(word -> List.copyOf(forms(word)).getLast())
            .collect(Collectors.toSet());
    }

    /** 붙여 쓴 말(회원승인)을 안내에 있는 말로 나눈다. 한 글자라도 남으면 null. */
    private static List<String> split(String word, Set<String> vocabulary) {
        List<List<String>> upTo = new ArrayList<>(Collections.nCopies(word.length() + 1, null));
        upTo.set(0, List.of());
        for (int end = 2; end <= word.length(); end++) {
            for (int start = 0; start <= end - 2 && upTo.get(end) == null; start++) {
                String piece = word.substring(start, end);
                if (upTo.get(start) != null && vocabulary.contains(piece)) {
                    List<String> pieces = new ArrayList<>(upTo.get(start));
                    pieces.add(piece);
                    upTo.set(end, pieces);
                }
            }
        }
        return upTo.get(word.length());
    }

    /** 원래 말, 붙은 말을 차례로 뗀 형태, 같은 뜻의 말 순서. */
    private static Set<String> forms(String word) {
        Set<String> forms = new LinkedHashSet<>();
        String form = word;
        while (forms.add(form)) {
            Matcher ending = ENDING.matcher(form);
            if (ending.matches()) form = ending.group(1);
        }
        for (String each : List.copyOf(forms)) {
            Matcher verb = VERB_ENDING.matcher(each);
            String same = verb.matches() ? SAME_WORD.get(verb.group(1)) : null;
            if (same != null) forms.add(same);
        }
        return forms;
    }

    private static Stream<String> words(String text) {
        return Arrays.stream(text.split("[^\\p{L}\\p{N}]+")).filter(word -> !word.isEmpty());
    }

    /**
     * 띄어쓰기가 달라도 같은 말로 본다. "회원 수"는 회원에 대한 질문과 섞이지 않게 한 낱말로 붙인다.
     * 예약은 PT 안내에만 있는 말이라, 루틴이라고 밝히지 않으면 PT 예약으로 본다. PT 가 꺼져 있으면 답이 없다.
     */
    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("\\s+", " ").strip()
            .replaceAll("(보여|알려|가르쳐) (?=줘|주세요)", "$1")
            .replaceAll("(?<!\\p{L})안(?=돼|되)", "안 ")
            .replaceAll("(?<=[는할])법", " 법")
            .replaceAll("회원 수(?=[는를가도]|보다|[^\\p{L}]|$)", "회원수")
            .replaceFirst("^(?!.*(?:루틴|pt))(.*?)예약", "$1pt 예약");
    }
}
