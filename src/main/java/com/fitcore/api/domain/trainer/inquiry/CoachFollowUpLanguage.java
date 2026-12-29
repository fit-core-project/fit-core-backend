package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Day;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Ranking;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Scope;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;

/**
 * 짧게 이어 묻는 말("지난달만 보면?", "수요일은 누구야?")을 CoachIntent 가 아는 말로 바꾼다. 주제나 기간을 스스로 정하지 않는다.
 *
 * <p>질문이 처음부터 끝까지 아는 낱말일 때만 바꾸고, 하나라도 모르면 받은 그대로 돌려준다. 이름, 다른 주제, 비교하는 말은
 * 모르는 낱말이므로 앞 답의 주제가 붙지 않는다. 묻는 값도 앞 답에 있던 것(asks)이어야 한다. 말한 기간은 글자 그대로 넘겨서
 * 답할 수 없는 기간이면 CoachIntent 가 되묻게 한다.
 */
final class CoachFollowUpLanguage {
    /** 띄어쓰기를 뺀 길이. 이보다 길면 짧게 이어 묻는 말이 아니다. */
    private static final int LONGEST = 30;

    /** 묻는 낱말 뒤의 어미. "이야", "이나 돼", "정도 나왔어". */
    private static final String ASKED = "(?:이?나(?![와왔오])|정도|쯤)?(?:이?야|이?에요|이?예요|인가요?|이?지요?|이?죠|이?니|이?었어요?"
        + "|였어요?|이?었지|였지|일까요?|입니까|돼요?|되나요?|되니|되지|됐어요?|나와요?|나오나요?|나왔어요?|나왔나요?|나왔지)?";
    /** "늘었", "있" 처럼 끊긴 말 뒤의 어미. */
    private static final String VERB = "(?:었|았)?(?:어요?|아요?|나요?|니|지요?|죠|는지|을까요?|습니까|네요?)?";
    private static final String PERSON = "(?:(?:지금|현재)?(?:이|그|해당|선택[한된]|고른)회원님?(?!들)|이(?:사람|친구)(?!들)"
        + "|이분(?![명석류기할량야포당위])|얘(?![기들]))";
    /** 조사 "이". "이 회원", "이번 달"의 이는 다음 낱말의 첫 글자다. */
    private static final String IT = "이(?!회원|사람|친구|[번달주분])";
    private static final String SHOW = "(?:보여|알려)?(?:주세요|줘요?|줄래요?|줄수있어요?|볼까요?|봐요?|보면)";

    /**
     * 아는 낱말. 같은 자리에서는 가장 길게 맞는 것을 고른다. 조사는 기간과 회원 뒤에서만 읽는다. 따로 두면 "이도은은"처럼 조사로만
     * 이루어진 이름을 지나친다.
     */
    private enum Word {
        // 뜻을 더하지 않는 말. 지금, 요즘, 최근은 앞 답의 기간과 다른 때를 말하므로 넣지 않는다.
        LINK("그럼|그러면|그렇다면|그리고|그런데|근데|그때는?|그건|그게|혹시|좀|다시|한번|따로|총|잘"
            + "|(?:알려|보여|말해|찾아|확인해)" + SHOW + "|궁금해요?|어때요?|어땠어요?|어떤가요?"),
        CONFIRM("(?:[는은인](?:거|건|게)|거|건|게)?(?:맞(?:아요?|나요?|지요?|죠|니)|아니(?:고|야|지요?|죠|에요|예요|니|겠지)"
            + "|아닌(?:가요?|지|거지|거야|거죠))|[는인]?(?:거|건)(?:야|지|가요?|죠|예요|에요)"),

        // 언제, 누구. 1번 묶음이 남길 말이고 2번이 조사다.
        TIME("((?:최근|지난)[두이]주일?(?:간|동안)?|두주(?:일|간|동안)|이주일(?:간|동안)?"
            + "|(?:최근|지난)?(?:보름|세달|석달|삼개월)(?:간|동안)?|(?:최근|지난)?\\d{1,3}(?:년|월|일|주일?|개월|달)(?:간|동안)?"
            + "|(?:최근|지난|요)한달(?:간|동안)?|한달(?:간|동안)|일주일(?:간|동안)?"
            + "|(?:이번|다음|지난)?주말|오늘|금일|이번주|금주|다음주|담주|이번달|이달|지난달|저번달|전월"
            + "|어제|그제|그저께|내일(?!정)|모레|지난주|저번주|다다음주|다음달|지지난[주달]|저저번[주달]|작년|올해|내년|지난해"
            + "|상반기|하반기|지난분기|[월화수목금토일](?:요일|욜))"
            + "(날?(?:기준)?(?:으로는|으로만|으로|로는|로만|로|에는|에도|에만|에서는|에서|에|엔|은|는|도|만|을|를|" + IT + ")?)"),
        MEMBER("(" + PERSON + ")(은|는|가|도|만|의|" + IT + ")?"),
        INSTEAD(PERSON + "은?(?:말고는?|대신에?)"),
        OWNER("내|제|나의|저의"),
        ALL("전체|전부|모든"),
        LESSON("(?:pt|피티)?(?:일정|스케[줄쥴]|수업|예약|캘린더|시간표|레슨)(?:은|는|가|을|를|도|만|에|" + IT + ")?"
            + "|(?:pt|피티)(?:은|는|가|를|도)?"),

        // 기간이나 회원만 바꿔 다시 보자는 말. SHIFT 는 일정에서는 예약을 옮긴다는 뜻일 수 있다.
        VIEW("(?:놓고|두고)?(?:보면|본다면|보자면|봤을때는?|볼때는?|볼까요?|볼래요?)"
            + "|(?:넓히|좁히|한정하|제한하|따지|치)(?:면|자면)|(?:넓혀|좁혀|한정해|제한해|따져)서?" + SHOW
            + "|어떻게(?:돼요?|되나요?|되니|되지|됐어요?|됩니까)"),
        SHIFT("(?:바꾸|하|늘리|줄이|잡으)면|(?:바꿔|늘려|줄여)서?(?:보면|볼까요?)"),

        // 묻는 값.
        RATE("(?:몇(?:퍼센트|퍼|프로(?!틴))|퍼센트|비율)(?:은|는|가|" + IT + ")?" + ASKED),
        COUNT("몇[번회]" + ASKED),
        DAYS("(?:며칠|몇일)" + ASKED),
        CLOCK("몇시(?:에|쯤|부터)?" + ASKED),
        LESSONS("몇(?:개|건|타임)" + ASKED),
        WEIGHT("(?:몇(?:키로|킬로)(?:그램)?|몇kg|최고(?:기록|중량)?(?:은|는|가|" + IT + ")?)" + ASKED),
        GRAM("몇(?:그램|g)" + ASKED),
        AMOUNT("얼마(?!나|큼)" + ASKED),
        HOW_MUCH("얼마(?:나|큼|만큼)" + ASKED),
        WHEN("언제" + ASKED),
        WHO("(?:(?:회원|사람)[은이]?)?(?:누구(?:누구)?|누가|몇명)(?:는|가|를)?" + ASKED),
        NOBODY("아무도"),
        PRESENT("있" + VERB),
        ABSENT("없" + VERB),
        FREE("비어(?:있" + VERB + "|요)?|비었" + VERB + "|비나요?"),
        VISIT("안?(?:와요?|오(?:나요?|니|지요?|죠|는지|시나요?)|올까요?|온대요?)"),
        VISITED("[안못]?(?:나?왔|나?오셨)" + VERB),
        FELL("안?빠졌" + VERB),
        DID("했" + VERB),
        LIFTED("(?:들었|찍었)" + VERB),
        ATE("먹었" + VERB),
        MET("(?:목표(?:는|를|도|치는)?)?다?(?:채웠|달성했|넘겼)" + VERB),
        REMAIN("(?:얼마나|얼마)?남(?:았" + VERB + "|은(?:거|건|게)" + ASKED + ")"),
        LOWEST("(?:가장|제일|젤)(?:낮|저조)(?:아요?|은(?:가요?|지|거야)?|나요?|했어요?|해요?|니|지|" + VERB + ")"),
        STALLED("정체(?:기|중|상태)?(?:는|은|가|도)?(?:된|됐" + VERB + "|되었" + VERB + "|" + ASKED + ")"
            + "|제자리(?:걸음)?(?:는|은)?" + ASKED + "|그대로" + ASKED + "|(?:멈췄|안늘었|안올랐|못늘었)" + VERB
            + "|안늘(?:어요?|고있" + VERB + ")|늘지(?:는|도|를)?[않못](?:았|했|고있)?" + VERB),
        CHANGED("(?:좀|많이)?(?:늘었|늘어났|올랐|올라갔|줄었|줄어들었|떨어졌|내렸|내려갔|좋아졌|변했|달라졌|성장했)" + VERB
            + "|(?:좀|많이)?(?:늘|오르|줄|떨어지|성장하)고있" + VERB + "|(?:추이|추세|변화|흐름)(?:는|은|가|도)?" + ASKED);

        private final Pattern pattern;

        Word(String pattern) {
            this.pattern = Pattern.compile(pattern);
        }
    }

    /** 질문의 틀이 되는 말. 이것만으로는 어떤 값도 묻지 않는다. */
    private static final Set<Word> FRAME = EnumSet.range(Word.LINK, Word.SHIFT);
    /** 회원 한 명이 아니라 트레이너의 일정 전체를 봐야 답할 수 있는 말. 빈 시간은 고른 회원의 일정만으로는 알 수 없다. */
    private static final Set<Word> WHOLE = EnumSet.of(Word.WHO, Word.NOBODY, Word.FREE);

    /** kept 는 바꾼 질문에 그대로 남길 글자, only 는 "만"이나 "기준"처럼 그것으로 좁힌다는 표시. */
    private record Token(Word word, String kept, boolean only) {
    }

    private CoachFollowUpLanguage() {
    }

    /** last 와 lastPeriod 는 앞 답의 context 를 확인한 값이고 없으면 null 이다. */
    static String normalize(String question, Subject last, When lastPeriod) {
        String text = Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replace("%", "퍼센트").replaceAll("[^\\p{L}\\p{N}]+", "");
        if (text.length() > LONGEST) return question;
        List<Token> tokens = tokens(text);
        Set<Word> words = tokens.stream().map(Token::word)
            .collect(Collectors.toCollection(() -> EnumSet.noneOf(Word.class)));
        Set<Word> asked = EnumSet.copyOf(words);
        asked.removeAll(FRAME);
        String times = tokens.stream().filter(token -> token.word() == Word.TIME).map(Token::kept)
            .collect(Collectors.joining(" "));

        if (words.contains(Word.LESSON)) {
            return namesOwnAgenda(tokens, words, asked) ? ownAgenda(text, words, times, last, lastPeriod) : question;
        }
        // 일정이라는 말 없이 "내", "전체"나 "이 회원 말고"만으로는 무엇을 찾는지 알 수 없다.
        if (words.contains(Word.OWNER) || words.contains(Word.ALL) || words.contains(Word.INSTEAD)) return question;

        boolean member = words.contains(Word.MEMBER);
        boolean narrowed = words.contains(Word.VIEW) || words.contains(Word.SHIFT) || tokens.stream().anyMatch(Token::only);
        if (asked.isEmpty() && !(narrowed && (member || !times.isEmpty()))) return question;
        if (!asks(last).containsAll(asked) || !continues(last, words, asked, times)) return question;
        if (last == Topic.AGENDA) return agenda(times, member, asked, lastPeriod);

        String target = "그럼 " + times + (member ? " 이 회원" : "");
        if (last == Topic.BENCH_TREND || last == Topic.PLATEAU) {
            if (asked.contains(Word.STALLED)) return target + " 벤치 정체야?";
            if (asked.contains(Word.CHANGED)) return target + " 벤치 추이는?";
        }
        return times.isEmpty() && !member ? "그럼?" : target + "은?";
    }

    /** 앞 답이 알려 준 값. 여기 없는 것을 물으면 앞 주제를 잇는 말이 아니다. */
    private static Set<Word> asks(Subject last) {
        return switch (last) {
            case null -> Set.of();
            case Ranking ranking -> switch (ranking) {
                case LOW_ATTENDANCE -> Set.of(Word.WHO, Word.RATE, Word.LOWEST);
                case ROSTER_PLATEAU -> Set.of(Word.WHO, Word.STALLED);
            };
            case Topic topic -> switch (topic) {
                case GUIDE, UNKNOWN -> Set.of();
                case PT_BALANCE -> Set.of(Word.COUNT, Word.REMAIN);
                case PT_UNSCHEDULED, INACTIVE -> Set.of(Word.WHO);
                case AGENDA -> Set.of(Word.CLOCK, Word.LESSONS, Word.WHEN, Word.WHO, Word.NOBODY, Word.PRESENT, Word.ABSENT,
                    Word.FREE, Word.VISIT);
                case ATTENDANCE -> Set.of(Word.RATE, Word.COUNT, Word.HOW_MUCH, Word.VISITED, Word.FELL, Word.DID);
                case WORKOUT_DATES -> Set.of(Word.DAYS, Word.COUNT, Word.HOW_MUCH, Word.WHEN, Word.DID);
                case BENCH_TREND, PLATEAU -> Set.of(Word.WEIGHT, Word.AMOUNT, Word.HOW_MUCH, Word.LIFTED, Word.STALLED,
                    Word.CHANGED);
                case BODY_TREND -> Set.of(Word.WEIGHT, Word.RATE, Word.AMOUNT, Word.HOW_MUCH, Word.FELL, Word.STALLED,
                    Word.CHANGED);
                case PROTEIN_GOAL -> Set.of(Word.GRAM, Word.AMOUNT, Word.HOW_MUCH, Word.ATE, Word.MET, Word.REMAIN);
                case CALORIE_DEFICIT -> Set.of(Word.AMOUNT, Word.HOW_MUCH);
            };
        };
    }

    /** 아는 낱말만 있어도 앞 주제를 그대로 이으면 뜻이 달라지는 경우를 거른다. */
    private static boolean continues(Subject last, Set<Word> words, Set<Word> asked, String times) {
        boolean member = words.contains(Word.MEMBER);
        if (last == null || last instanceof Topic topic && topic.scope == Scope.NONE) return false;
        // 정체인지와 늘었는지는 다른 답이다.
        if (asked.contains(Word.STALLED) && asked.contains(Word.CHANGED)) return false;
        if (last == Topic.AGENDA) {
            // "이 회원은 비어 있어?"는 회원의 시간을, "누가 없어?"는 예약이 없는 회원을 묻는 말일 수 있다.
            boolean whole = asked.stream().anyMatch(WHOLE::contains);
            boolean missing = asked.contains(Word.WHO) && (asked.contains(Word.ABSENT) || asked.contains(Word.FREE));
            return !words.contains(Word.SHIFT) && !(member && whole) && !missing;
        }
        // 남은 횟수는 지금 값뿐이다. "3개월로 늘리면?"은 등록을 늘리는 말일 수 있다.
        if (last == Topic.PT_BALANCE) return times.isEmpty();
        if (last instanceof Ranking || last instanceof Topic topic && topic.scope == Scope.ROSTER) {
            boolean compares = asked.contains(Word.LOWEST) || asked.contains(Word.STALLED);
            return !member && (!compares || asked.contains(Word.WHO));
        }
        return true;
    }

    /** 요일의 주는 CoachIntent 가 앞 답에서 이어받는다. */
    private static String agenda(String times, boolean member, Set<Word> asked, When lastPeriod) {
        boolean whole = asked.stream().anyMatch(WHOLE::contains);
        return "그럼 " + window(times, asked, lastPeriod) + (member ? " 이 회원" : whole ? " 내" : "") + " 일정은?";
    }

    /** 하루의 일정에 이어 "언제"라고 물으면 그 하루가 아니라 그 주에서 찾는다. */
    private static String window(String times, Set<Word> asked, When lastPeriod) {
        if (!times.isEmpty() || !asked.contains(Word.WHEN)) return times;
        if (lastPeriod instanceof Day day) return day.week() == Period.NEXT_WEEK ? "다음주" : "이번주";
        return lastPeriod == Period.TODAY ? "이번주" : times;
    }

    /**
     * "이 회원 말고 내 전체 일정", "내 다음 주 일정"처럼 트레이너의 일정이라고 말했는지. "내 일정"은 CoachIntent 가 이미 안다.
     * 새 질문에서도 회원을 골라 둔 채 물을 수 있어 앞 답이 없어도 읽는다.
     */
    private static boolean namesOwnAgenda(List<Token> tokens, Set<Word> words, Set<Word> asked) {
        if (words.contains(Word.MEMBER) || words.contains(Word.SHIFT) || !asks(Topic.AGENDA).containsAll(asked)) return false;
        if (asked.contains(Word.WHO) && (asked.contains(Word.ABSENT) || asked.contains(Word.FREE))) return false;
        if (words.contains(Word.INSTEAD)) return words.contains(Word.OWNER) || words.contains(Word.ALL);
        List<Word> order = tokens.stream().map(Token::word).toList();
        int owner = order.indexOf(Word.OWNER);
        return owner >= 0 && order.indexOf(Word.LESSON) > owner + 1;
    }

    /** 앞 답이 일정이고 이어 묻는 말일 때만 그 기간을 이어받게 한다. */
    private static String ownAgenda(String text, Set<Word> words, String times, Subject last, When lastPeriod) {
        boolean follows = words.contains(Word.INSTEAD) || text.matches("(?:그럼|그러면|그리고|그때).*|.*[은는도]요?");
        if (last != Topic.AGENDA || !follows) return times + " 내 일정 알려줘";
        return "그럼 " + window(times, words, lastPeriod) + " 내 일정은?";
    }

    /** 처음부터 끝까지 아는 낱말로 나눈 것. 모르는 글자가 하나라도 있으면 비어 있다. */
    private static List<Token> tokens(String text) {
        List<Token> tokens = new ArrayList<>();
        for (int at = 0; at < text.length();) {
            Token longest = null;
            int end = at;
            for (Word word : Word.values()) {
                Matcher matcher = word.pattern.matcher(text).region(at, text.length());
                if (!matcher.lookingAt() || matcher.end() <= end) continue;
                end = matcher.end();
                boolean framed = matcher.groupCount() == 2;
                String particle = framed && matcher.group(2) != null ? matcher.group(2) : "";
                longest = new Token(word, framed ? matcher.group(1) : "", particle.matches(".*(?:만|기준).*"));
            }
            if (longest == null) return List.of();
            tokens.add(longest);
            at = end;
        }
        return tokens;
    }
}
