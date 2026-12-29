package com.fitcore.api.domain.trainer.inquiry;

import java.text.Normalizer;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Day;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Ranking;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;

/**
 * 한 질문에 여러 조회가 있을 때 어느 기간과 대상이 어느 조회의 것인지 질문의 순서로 정한다. 모델이 고른 도구는 이 결과와 하나씩
 * 맞아야 한다. 맞지 않으면 고쳐 쓰지 않고 거절하며, 모델이 기간을 비웠을 때만 질문의 기간으로 채운다.
 *
 * <p>낱말은 CoachLexemes 가 읽은 것만 쓴다. 접속하는 말은 낱말에 남지 않으므로 원문에서 나누되, 나눈 두 쪽을 따로 읽은 낱말이
 * 나누기 전과 같을 때만 나눈다. 그래서 "결과"의 과나 "최고"의 고에서 끊기지 않고, 붙여 쓴 질문도 같은 결과가 된다.
 */
final class CoachToolPeriods {
    private CoachToolPeriods() {}

    enum Refusal { SUBJECT, PERIOD }

    /** 실행할 조회 하나. who 는 질문 전체가 아니라 그 절에서 말한 대상이다. */
    record Step(Subject subject, When period, Who who) {}

    /** steps 는 질문에서 말한 순서다. refusal 이 있으면 비어 있다. */
    record Plan(List<Step> steps, Refusal refusal) {}

    // ---------------------------------------------------------------- 낱말

    private enum Concept { BALANCE, SCHEDULE, ATTENDANCE, WORKOUT, LIFT, CALORIE, PROTEIN, BODY }

    /** 그 말만으로 무엇을 묻는지 알 수 있는 낱말. */
    private static Concept strong(String word) {
        return switch (word) {
            case "잔여", "잔량", "남다", "남은", "남았어", "소진", "차감", "이용권", "보유" -> Concept.BALANCE;
            case "일정", "스케줄", "예약", "약속", "달력", "잡다", "잡힌", "잡혀", "미예약", "무예약" -> Concept.SCHEDULE;
            case "출석", "참석", "출석률", "참석률", "불참", "노쇼", "결석", "결석자", "참여율" -> Concept.ATTENDANCE;
            case "한날", "다녀오다", "미운동", "미방문", "미참여", "미출석", "공백" -> Concept.WORKOUT;
            case "벤치", "벤치프레스", "정체", "정체기", "제자리", "멈춤", "안늘다" -> Concept.LIFT;
            case "칼로리", "열량", "적자", "마이너스" -> Concept.CALORIE;
            case "단백질" -> Concept.PROTEIN;
            case "체성분", "인바디", "체중", "몸무게", "체지방", "체지방률", "골격근량", "근육량" -> Concept.BODY;
            default -> null;
        };
    }

    /** 다른 말을 꾸미기도 하는 낱말. 뜻이 분명한 말이 곁에 없을 때만 조회로 본다. */
    private static Set<Concept> weak(String word) {
        return switch (word) {
            case "피티", "수업", "세션", "레슨", "퍼스널트레이닝" -> Set.of(Concept.SCHEDULE, Concept.ATTENDANCE, Concept.BALANCE);
            case "횟수", "회차", "몇회", "몇번", "회", "등록", "사용", "완료" ->
                Set.of(Concept.BALANCE, Concept.ATTENDANCE, Concept.WORKOUT);
            case "시간", "날짜", "언제", "예정", "비다", "비어" -> Set.of(Concept.SCHEDULE);
            case "방문", "나오다" -> Set.of(Concept.SCHEDULE, Concept.ATTENDANCE, Concept.WORKOUT);
            case "빠지다", "참여" -> Set.of(Concept.ATTENDANCE, Concept.WORKOUT);
            case "운동", "훈련", "헬스", "헬스장", "쉬다" -> Set.of(Concept.WORKOUT);
            case "중량", "무게", "볼륨", "근력", "증량", "늘다" -> Set.of(Concept.LIFT);
            case "에너지", "소모" -> Set.of(Concept.CALORIE);
            case "식단", "식사", "섭취", "영양" -> Set.of(Concept.CALORIE, Concept.PROTEIN);
            case "감량" -> Set.of(Concept.BODY);
            default -> Set.of();
        };
    }

    private static final List<String> REMAINING = List.of("잔여", "잔량", "남다", "남은", "남았어");
    private static final String COUNT = "횟수 회차 몇회 몇번 회";
    private static final String LESSON = "피티 수업 세션 레슨 이용권";
    /** 답할 수 없는 기간. CoachGrounding 이 거절하는 말에 하루로 바꾸지 못한 내일과 월말을 더한 것이다. */
    private static final String UNSUPPORTED = "지난주 어제 모레 내일 한달 두달 일주일 주말 평일 분기 이번달말 부터";
    /** 나누면 없어지거나 달라지는 말. 나눈 앞뒤를 견줄 때 뺀다. 답을 달라는 말은 사전에 따라 적히기도 하고 빠지기도 한다. */
    private static final Set<String> LINKS = Set.of("그리고", "하고", "랑", "이랑", "하다", "같이", "함께", "알려줘", "보여줘", "알려");

    private static boolean has(List<String> words, String any) {
        return Arrays.stream(any.split(" ")).anyMatch(words::contains);
    }

    private static When period(String word) {
        return switch (word) {
            case "오늘" -> Period.TODAY;
            case "이번주", "주간" -> Period.THIS_WEEK;
            case "다음주" -> Period.NEXT_WEEK;
            case "이번달", "이달", "월간" -> Period.THIS_MONTH;
            case "지난달", "저번달" -> Period.LAST_MONTH;
            case "이주", "이주일", "보름", "십사일" -> Period.LAST_14_DAYS;
            case "세달", "삼개월" -> Period.LAST_3_MONTHS;
            default -> null;
        };
    }

    // ---------------------------------------------------------------- 절

    /** 앞에서 문장이 끝났으면 hard. "이랑"이나 쉼표처럼 말을 나란히 놓았으면 아니다. */
    private record Clause(String text, List<String> words, boolean hard) {}

    private static final String NOT_ENDED = "(?!\\s*(?:있|싶|나서|나니))";
    private static final Pattern LINK = Pattern.compile("(?<soft>\\s*(?:[,，、/·&+]|및|그리고|이랑|랑"
        + "|(?<![안못]\\s?|확인|조회|정리|체크|부탁|궁금|말|말씀)하고" + NOT_ENDED + "|과|와)\\s*(?:그리고\\s*)?)"
        + "|(?<hard>[.?!;\\n]+\\s*|(?:줘요?|주세요|줄래요?|(?<![그최말빼참하]|리)고" + NOT_ENDED
        + "|(?<=확인|조회|정리|체크|부탁|궁금|말|말씀)하고)[.?!,;\\s]*)(?:그리고\\s*|그런데\\s*|근데\\s*)?");

    private static List<Clause> clauses(String text, List<String> words) {
        List<Clause> clauses = new ArrayList<>();
        boolean hard = false;
        int from = 0;
        String rest = text;
        List<String> all = words;
        var link = LINK.matcher(text);
        for (int at = 0; link.find(at);) {
            // "추이랑"의 이는 추이의 글자다. 이랑으로 나누지 못하면 랑으로 나누어 본다.
            at = link.group().strip().startsWith("이랑") ? text.indexOf('랑', link.start()) : link.end();
            boolean ends = link.group("hard") != null;
            // 끝맺는 말은 앞 절에 남기고, 잇는 말은 버린다.
            String before = text.substring(from, ends ? link.end("hard") : link.start());
            String after = text.substring(link.end());
            if (before.isBlank() || after.isBlank()) continue;
            var left = CoachLexemes.read(before);
            var right = left.isEmpty() ? left : CoachLexemes.read(after);
            if (right.isEmpty() || !plain(all).equals(plain(Stream.concat(left.stream(), right.stream()).toList()))) continue;
            clauses.add(new Clause(before, left, hard));
            hard = ends;
            from = link.end();
            at = from;
            rest = after;
            all = right;
        }
        clauses.add(new Clause(rest, all, hard));
        return clauses;
    }

    private static List<String> plain(List<String> words) {
        return words.stream().filter(word -> !LINKS.contains(word)).toList();
    }

    // ---------------------------------------------------------------- 조회와 기간

    /** 말한 기간의 묶음. 함께 쓰는 조회는 같은 묶음을 가리켜, 뒤에 붙은 기간도 함께 받는다. */
    private static final class Group {
        private final Set<When> periods;
        private final boolean schedule;

        private Group(List<When> periods, Mention owner) {
            this.periods = new LinkedHashSet<>(periods);
            this.schedule = owner.subjects.stream().allMatch(CoachToolPeriods::schedule);
        }
    }

    /** 질문에서 물은 것 하나. vague 는 뜻이 분명한 낱말이 없는 경우다. */
    private static final class Mention {
        private final Set<Subject> subjects;
        private final Clause clause;
        private final Who who;
        private final boolean vague;
        private Group group;
        private Bond bond = Bond.NONE;

        private Mention(Set<Subject> subjects, Clause clause, Who who, boolean vague) {
            this.subjects = subjects;
            this.clause = clause;
            this.who = who;
            this.vague = vague;
        }

        private void bind(Group to, Bond how) {
            group = to;
            bond = how;
        }
    }

    /** 기간이 조회에 이어진 까닭. OWN 은 바로 곁, SHARED 는 나란히 놓은 말, CARRIED 는 앞 문장, CONTEXT 는 앞 답의 기간이다. */
    private enum Bond { NONE, OWN, SHARED, CARRIED, CONTEXT }

    /** 나란한 기간들이거나 나란한 조회들이다. 둘 중 하나는 비어 있다. */
    private record Item(List<When> periods, List<Mention> mentions) {}

    private static final class Unsupported extends RuntimeException {
        private Unsupported() {
            super(null, null, false, false);
        }
    }

    private static boolean schedule(Subject subject) {
        return subject == Topic.AGENDA || subject == Topic.PT_UNSCHEDULED;
    }

    private static Set<Subject> subjects(Concept concept, List<String> words, Who who) {
        boolean everyone = who == Who.EVERYONE;
        boolean negative = has(words, "안 못 없다 없이 아직");
        return switch (concept) {
            case BALANCE -> Set.of(Topic.PT_BALANCE);
            case SCHEDULE -> !negative && !has(words, "미예약 무예약 비다 비어") ? Set.of(Topic.AGENDA)
                : everyone ? Set.of(Topic.PT_UNSCHEDULED) : Set.of(Topic.AGENDA, Topic.PT_UNSCHEDULED);
            case ATTENDANCE -> !everyone ? Set.of(Topic.ATTENDANCE)
                : has(words, "낮다 적다 부진") ? Set.of(Ranking.LOW_ATTENDANCE)
                : Set.of(Topic.ATTENDANCE, Ranking.LOW_ATTENDANCE);
            case WORKOUT -> !negative && !has(words, "미운동 미방문 미참여 미출석 공백 쉬다") ? Set.of(Topic.WORKOUT_DATES)
                : everyone ? Set.of(Topic.INACTIVE) : Set.of(Topic.WORKOUT_DATES, Topic.INACTIVE);
            case LIFT -> {
                boolean stalled = has(words, "정체 정체기 제자리 멈춤 안늘다 부진 그대로")
                    || negative && has(words, "증량 늘다 오르다 증가 중량 무게");
                yield stalled ? Set.of(everyone ? Ranking.ROSTER_PLATEAU : Topic.PLATEAU)
                    : has(words, "벤치 벤치프레스") ? Set.of(Topic.BENCH_TREND) : Set.of(Topic.PLATEAU);
            }
            case CALORIE -> Set.of(Topic.CALORIE_DEFICIT);
            case PROTEIN -> Set.of(Topic.PROTEIN_GOAL);
            case BODY -> Set.of(Topic.BODY_TREND);
        };
    }

    /** 이어진 낱말에서 물은 것들. "남은 일정"은 일정이고 "남은 칼로리"는 PT 횟수가 아니다. */
    private static List<Mention> mentions(List<String> run, Clause clause, Who who) {
        Set<Concept> sure = new LinkedHashSet<>();
        Set<Concept> maybe = new HashSet<>();
        for (int at = 0; at < run.size(); at++) {
            Concept concept = strong(run.get(at));
            if (concept == Concept.BALANCE && REMAINING.contains(run.get(at))) {
                List<String> next = run.subList(at + 1, run.size());
                boolean food = has(clause.words(), "단백질 칼로리 열량 식단 식사 섭취 영양")
                    && !has(clause.words(), COUNT + " " + LESSON);
                boolean booked = next.stream().anyMatch(word -> strong(word) == Concept.SCHEDULE) && !has(run, COUNT);
                if (food || booked) continue;
            }
            // "운동한 날"은 따로는 흐린 두 낱말이지만 함께면 운동한 날짜를 묻는 말이다.
            if (run.get(at).equals("날짜") && at > 0 && weak(run.get(at - 1)).equals(Set.of(Concept.WORKOUT))) {
                concept = Concept.WORKOUT;
            }
            if (concept != null) sure.add(concept);
            maybe.addAll(weak(run.get(at)));
        }
        if (!sure.isEmpty()) {
            return sure.stream().map(each -> new Mention(subjects(each, clause.words(), who), clause, who, false)).toList();
        }
        Set<Subject> any = maybe.stream().flatMap(each -> subjects(each, clause.words(), who).stream())
            .collect(Collectors.toSet());
        return any.isEmpty() ? List.of() : List.of(new Mention(any, clause, who, true));
    }

    /** 요일만 말하면 앞에서 말한 주의 요일이다. week 는 절을 넘어 이어진다. */
    private static List<Item> items(Clause clause, Who who, When[] week) {
        List<Item> items = new ArrayList<>();
        List<String> run = new ArrayList<>();
        List<When> said = new ArrayList<>();
        List<String> words = clause.words();
        for (int at = 0; at < words.size(); at++) {
            String word = words.get(at);
            String next = at + 1 < words.size() ? words.get(at + 1) : "";
            int day = word.length() == 3 && word.endsWith("요일") ? "월화수목금토일".indexOf(word.charAt(0)) : -1;
            When period = period(word);
            // 까지는 "오늘까지"일 때만 지금까지라는 뜻이라 기간을 바꾸지 않는다.
            if (has(List.of(word), UNSUPPORTED) || word.equals("까지") && (at == 0 || !words.get(at - 1).equals("오늘"))) {
                throw new Unsupported();
            }
            if (period == Period.TODAY && (next.equals("까지") || next.equals("기준"))) continue;
            if (at > 0 && words.get(at - 1).equals("다음")
                && (period == Period.LAST_14_DAYS || period == Period.LAST_3_MONTHS)) throw new Unsupported();
            boolean weekOfDay = (period == Period.THIS_WEEK || period == Period.NEXT_WEEK) && next.endsWith("요일")
                && next.length() == 3;
            if (period == Period.THIS_WEEK || period == Period.NEXT_WEEK) week[0] = period;
            if (weekOfDay) continue;
            if (day >= 0) {
                if (week[0] == null) throw new Unsupported();
                period = Day.of(week[0], word.substring(0, 1));
            }
            boolean excluded = next.equals("말고") || next.equals("제외");
            if (period != null) {
                if (excluded) continue;
                if (!run.isEmpty()) flush(items, run, clause, who);
                if (!said.contains(period)) said.add(period);
            } else if (strong(word) != null || !weak(word).isEmpty()) {
                if (excluded) {
                    run.clear();
                    continue;
                }
                if (!said.isEmpty()) {
                    items.add(new Item(List.copyOf(said), List.of()));
                    said.clear();
                }
                run.add(word);
            }
        }
        if (!run.isEmpty()) flush(items, run, clause, who);
        if (!said.isEmpty()) items.add(new Item(List.copyOf(said), List.of()));
        // "PT 이번 달 출석률"의 PT 는 출석률을 꾸미는 말이다. 바로 앞에 제 기간이 있을 때만 따로 물은 것이다.
        boolean clear = items.stream().flatMap(item -> item.mentions().stream()).anyMatch(mention -> !mention.vague);
        for (int at = items.size() - 1; clear && at >= 0; at--) {
            if (items.get(at).mentions().stream().noneMatch(mention -> mention.vague)) continue;
            // "수업은 다음 주 출석률은 지난달"처럼 저마다 뒤에 기간이 붙었으면 꾸미는 말이 아니다.
            boolean paired = items.size() > 2 && !items.getLast().periods().isEmpty();
            if (at == 0 && !paired || at == 2 && overlaps(items.get(0), items.get(2))) items.remove(at);
        }
        return items;
    }

    /** "벤치프레스 이번 달 중량"의 중량은 벤치프레스를 다시 말한 것이다. */
    private static boolean overlaps(Item clear, Item vague) {
        return clear.mentions().stream().anyMatch(each -> !each.vague
            && vague.mentions().stream().anyMatch(other -> !Collections.disjoint(each.subjects, other.subjects)));
    }

    private static void flush(List<Item> items, List<String> run, Clause clause, Who who) {
        List<Mention> found = mentions(run, clause, who);
        if (!found.isEmpty()) items.add(new Item(List.of(), found));
        run.clear();
    }

    /**
     * 절마다의 대상. 한 회원을 가리킨 질문에서는 따로 말하지 않은 절도 그 회원이다. 나란히 놓은 말은 앞의 "전체 회원"을 잇지만,
     * 다른 문장에서 전체를 물었다고 이 문장까지 전체로 넓히지 않는다.
     */
    private static List<Who> audiences(List<Clause> clauses, Who whole, boolean selected) {
        List<Who> said = clauses.stream().map(each -> CoachIntent.read(each.text(), selected, null, null).who()).toList();
        List<Boolean> asks = clauses.stream().map(each -> each.words().stream()
            .anyMatch(word -> strong(word) != null || !weak(word).isEmpty())).toList();
        boolean overall = false;
        for (int at = 0; at < said.size(); at++) overall |= said.get(at) == Who.EVERYONE && !asks.get(at);
        List<Who> audiences = new ArrayList<>();
        for (int at = 0; at < said.size(); at++) {
            Who who = said.get(at);
            if (who == Who.UNSAID) {
                boolean follows = at > 0 && !clauses.get(at).hard() && audiences.get(at - 1) == Who.EVERYONE;
                who = whole == Who.ONE ? Who.ONE : overall || follows ? Who.EVERYONE : Who.UNSAID;
            }
            audiences.add(who);
        }
        return audiences;
    }

    /** 기간은 뒤의 말을 꾸민다("이번 달 출석률"). 절이 조회로 시작해 기간으로 끝나면 앞의 말에 붙는다("출석률은 이번 달"). */
    private static List<Mention> attribute(List<Clause> clauses, List<Who> audiences, Subject last, When lastPeriod) {
        List<Mention> all = new ArrayList<>();
        List<Mention> loose = new ArrayList<>();
        List<When> pending = new ArrayList<>();
        When[] week = {last != Topic.AGENDA ? null : lastPeriod instanceof Day day ? day.week()
            : lastPeriod == Period.THIS_WEEK || lastPeriod == Period.NEXT_WEEK ? lastPeriod : null};
        Group current = null;
        Group carried = null;
        boolean trailing = false;
        for (int at = 0; at < clauses.size(); at++) {
            Clause clause = clauses.get(at);
            if (clause.hard()) {
                if (!all.isEmpty() && !pending.isEmpty()) current = append(all, loose, pending);
                carried = current == null ? carried : current;
                current = null;
                trailing = false;
                loose.clear();
            }
            List<Item> items = items(clause, audiences.get(at), week);
            long dates = items.stream().filter(item -> !item.periods().isEmpty()).count();
            boolean after = dates > 0 && dates * 2 == items.size() && items.getFirst().periods().isEmpty();
            for (int i = 0; i < items.size(); i++) {
                Item item = items.get(i);
                boolean end = i == items.size() - 1;
                if (!item.periods().isEmpty()) {
                    if (after) continue;
                    if (end && (items.size() > 1 || trailing)) {
                        pending.addAll(item.periods());
                        current = append(all, loose, pending);
                        trailing = true;
                    } else {
                        pending.addAll(item.periods());
                    }
                    continue;
                }
                List<Mention> asked = item.mentions();
                all.addAll(asked);
                if (after) pending.addAll(items.get(i + 1).periods());
                if (!pending.isEmpty()) {
                    current = new Group(pending, asked.getFirst());
                    pending.clear();
                    for (int k = 0; k < asked.size(); k++) asked.get(k).bind(current, k == 0 ? Bond.OWN : Bond.SHARED);
                    // "출석률이랑 벤치 추이 이번 달로"의 이번 달은 앞의 것에도 붙는다.
                    if (after) for (Mention each : loose) each.bind(current, Bond.SHARED);
                    loose.clear();
                } else if (current != null) {
                    for (Mention each : asked) each.bind(current, Bond.SHARED);
                } else {
                    for (Mention each : asked) if (carried != null) each.bind(carried, Bond.CARRIED);
                    loose.addAll(asked);
                }
                trailing = after;
            }
        }
        if (all.isEmpty() && last != null) {
            // "그럼 이번 달이랑 지난달은?"은 앞에서 물은 것을 다시 묻는 말이다.
            Mention again = new Mention(Set.of(last), clauses.getFirst(), audiences.getFirst(), false);
            all.add(again);
            if (!pending.isEmpty()) again.bind(new Group(pending, again), Bond.OWN);
        } else if (!all.isEmpty() && !pending.isEmpty()) {
            append(all, loose, pending);
        }
        return all;
    }

    /** 뒤에 조회가 없는 기간은 바로 앞의 조회에 더한다. "이번 달 출석률이랑 지난달"은 두 기간의 출석률이다. */
    private static Group append(List<Mention> all, List<Mention> loose, List<When> pending) {
        Mention target = all.getLast();
        if (target.group == null || target.bond == Bond.CARRIED) {
            target.bind(new Group(pending, target), Bond.OWN);
            for (Mention each : loose) if (each != target) each.bind(target.group, Bond.SHARED);
            loose.clear();
        } else {
            target.group.periods.addAll(pending);
        }
        pending.clear();
        return target.group;
    }

    // ---------------------------------------------------------------- 도구와 맞추기

    /** 답해야 하는 조회 하나. 기간이 둘이면 둘이다. */
    private record Slot(Mention mention, When period, Bond bond) {
        private List<Object> key() {
            return List.of(mention.subjects, mention.who, period == null ? "" : period);
        }

        /** 이 도구로 답할 때의 기간. 묻지 않은 기간이거나 다른 조회의 도구면 null. */
        private When accept(CoachIntentPlanner.Tool tool) {
            Subject subject = tool.subject();
            When chosen = tool.period();
            if (!mention.subjects.contains(subject)) return null;
            boolean own = bond == Bond.OWN;
            if (subject == Topic.PT_BALANCE) {
                // 남은 횟수는 지금 값뿐이다. 지난 기간이나 하루의 횟수를 물었으면 지금 값으로 바꿔 답하지 않는다.
                if (own && !Set.of(Period.TODAY, Period.THIS_WEEK, Period.NEXT_WEEK, Period.THIS_MONTH).contains(period)) return null;
                return chosen == null || chosen == Period.TODAY || chosen == period ? Period.TODAY : null;
            }
            // "다음 PT 언제"는 오늘이 아니라 이번 주에서 찾는다. CoachIntent 와 같은 규칙이다.
            When usual = subject == Topic.AGENDA && has(mention.clause.words(), "언제 다음") ? Period.THIS_WEEK : subject.usual();
            boolean plain = chosen == null || chosen == usual;
            if (period == null) return plain ? usual : null;
            boolean usable = subject.allows(period)
                && (period != Period.NEXT_WEEK || subject instanceof Topic topic && topic.future());
            if (own) return subject.allows(period) && (chosen == null || chosen == period) ? period : null;
            // 다음 주 일정과 나란히 물은 지난 기록에는 다음 주가 있을 수 없다. 답에는 쓴 기간을 밝힌다.
            if (!usable) return plain ? usual : null;
            boolean related = bond == Bond.SHARED || mention.group != null && mention.group.schedule == schedule(subject);
            if (chosen == null) return related || bond == Bond.CONTEXT ? period : usual;
            return chosen == period || !related && chosen == usual ? chosen : null;
        }
    }

    private static List<Slot> slots(String dated, List<String> words, CoachIntent input, Subject last, When lastPeriod,
                                    boolean selected) {
        List<Clause> clauses = clauses(dated, words);
        List<Mention> mentions = attribute(clauses, audiences(clauses, input.who(), selected), last, lastPeriod);
        // 기간을 하나도 말하지 않은 이어 묻는 말만 앞 답의 기간을 따른다. 이어 묻는 말인지는 CoachIntent 가 정했다.
        boolean undated = mentions.stream().allMatch(mention -> mention.group == null);
        When context = undated && lastPeriod != null && input.period() == lastPeriod ? lastPeriod : null;
        List<Slot> slots = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        for (Mention mention : mentions) {
            List<Slot> found = mention.group != null && !mention.subjects.equals(Set.of(Topic.PT_BALANCE))
                ? mention.group.periods.stream().map(period -> new Slot(mention, period, mention.bond)).toList()
                : mention.group != null ? List.of(new Slot(mention, mention.group.periods.iterator().next(), mention.bond))
                : List.of(new Slot(mention, context, context == null ? Bond.NONE : Bond.CONTEXT));
            for (Slot slot : found) if (seen.add(slot.key())) slots.add(slot);
        }
        return slots;
    }

    /** 모든 물음에 도구가 하나씩 있고 남는 도구가 없을 때만 참. 뜻이 분명하지 않은 말은 다른 도구가 이미 답하면 된다. */
    private static boolean match(List<Slot> slots, int at, List<CoachIntentPlanner.Tool> tools, Set<Integer> used,
                                 List<Step> steps, boolean subjectsOnly) {
        if (at == slots.size()) return used.size() == tools.size();
        Slot slot = slots.get(at);
        for (int i = 0; i < tools.size(); i++) {
            var tool = tools.get(i);
            When period = subjectsOnly && slot.mention().subjects.contains(tool.subject()) ? tool.subject().usual()
                : slot.accept(tool);
            if (period == null || !used.add(i)) continue;
            steps.add(new Step(tool.subject(), period, slot.mention().who));
            if (match(slots, at + 1, tools, used, steps, subjectsOnly)) return true;
            steps.removeLast();
            used.remove(i);
        }
        return slot.mention().vague && tools.stream().anyMatch(tool -> slot.accept(tool) != null)
            && match(slots, at + 1, tools, used, steps, subjectsOnly);
    }

    /** 둘 이상의 도구를 질문과 맞춘다. 하나라도 묻지 않은 것이거나, 물은 것이 빠졌거나, 짝이 바뀌었으면 거절한다. */
    static Plan plan(String dated, LocalDate today, List<CoachIntentPlanner.Tool> tools, CoachIntent input, Subject last,
                     When lastPeriod, boolean selected) {
        String text = tomorrow(Normalizer.normalize(dated, Normalizer.Form.NFKC), today);
        List<String> words = CoachLexemes.read(text);
        if (words.isEmpty()) return new Plan(List.of(), Refusal.SUBJECT);
        List<Slot> slots;
        try {
            slots = slots(text, words, input, last, lastPeriod, selected);
        } catch (Unsupported e) {
            return new Plan(List.of(), Refusal.PERIOD);
        }
        List<Step> steps = new ArrayList<>();
        if (!match(slots, 0, tools, new HashSet<>(), steps, false)) {
            boolean dates = match(slots, 0, tools, new HashSet<>(), new ArrayList<>(), true);
            return new Plan(List.of(), dates ? Refusal.PERIOD : Refusal.SUBJECT);
        }
        // 회원 전체를 읽는 조회는 그 절에 전체를 묻는 말이 있어야 한다. 다른 절의 "누구"를 빌리지 않는다.
        for (Step step : steps) {
            if (step.subject() instanceof Topic topic && topic.scope != CoachIntent.Scope.ROSTER) continue;
            boolean said = step.who() == Who.EVERYONE || slots.stream().map(Slot::mention)
                .filter(mention -> mention.subjects.contains(step.subject()) && mention.who == step.who())
                .anyMatch(mention -> CoachGrounding.permits(mention.clause.words(), step.subject(), last, step.who()));
            if (!said) return new Plan(List.of(), Refusal.SUBJECT);
        }
        return new Plan(List.copyOf(steps), null);
    }

    /** 도구 하나만 골랐는데 따로 떨어진 다른 물음이 남는지. 나누지 못한 말은 하나로 보아 지금까지의 답을 막지 않는다. */
    static boolean omits(String dated, Subject subject, CoachIntent input, boolean selected) {
        String text = Normalizer.normalize(dated, Normalizer.Form.NFKC);
        List<Clause> clauses = clauses(text, CoachLexemes.read(text));
        if (clauses.size() < 2) return false;
        try {
            List<Mention> asked = attribute(clauses, audiences(clauses, input.who(), selected), null, null);
            Set<Clause> answered = asked.stream().filter(mention -> mention.subjects.contains(subject))
                .map(mention -> mention.clause).collect(Collectors.toSet());
            return !answered.isEmpty() && asked.stream().anyMatch(mention -> !answered.contains(mention.clause));
        } catch (Unsupported e) {
            // 답할 수 없는 기간은 도구 하나의 기간 검사가 거절한다.
            return false;
        }
    }

    /** 다른 날짜와 함께 말한 내일은 앞에서 요일로 바뀌지 않았다. KST 의 오늘을 기준으로 이번 주나 다음 주의 요일로 적는다. */
    private static String tomorrow(String text, LocalDate today) {
        LocalDate next = today.plusDays(1);
        return text.replaceAll("내일(?!정)", (next.getDayOfWeek() == DayOfWeek.MONDAY ? "다음 주 " : "이번 주 ")
            + next.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.KOREAN));
    }

    // ---------------------------------------------------------------- 답에 붙이는 이름

    /** 여러 답을 이어 붙일 때 무엇의 언제 답인지 밝히는 말. 받은 글자를 쓰지 않는다. */
    static String title(Step step, boolean selected) {
        String when = step.subject() == Topic.PT_BALANCE ? "현재" : step.period() instanceof Day day
            ? label(day.week()) + " " + "월화수목금토일".charAt(day.ordinal() % 7) + "요일" : label((Period) step.period());
        String what = step.subject() instanceof Ranking ranking
            ? ranking == Ranking.LOW_ATTENDANCE ? "출석률 낮은 회원" : "중량 정체 회원"
            : switch ((Topic) step.subject()) {
                case PT_BALANCE -> "남은 PT 횟수";
                case PT_UNSCHEDULED -> "PT 안 잡힌 회원";
                case INACTIVE -> "운동 안 한 회원";
                case AGENDA -> selected && step.who() != Who.EVERYONE && step.who() != Who.TRAINER
                    ? "선택한 회원 PT 일정" : "전체 PT 일정";
                case ATTENDANCE -> "PT 출석";
                case WORKOUT_DATES -> "운동한 날";
                case BENCH_TREND -> "벤치프레스 추이";
                case PLATEAU -> "벤치프레스 정체";
                case CALORIE_DEFICIT -> "칼로리 적자";
                case PROTEIN_GOAL -> "단백질 목표";
                case BODY_TREND -> "체중·체성분 변화";
                case GUIDE, UNKNOWN -> "안내";
            };
        return when + " " + what;
    }

    private static String label(Period period) {
        return switch (period) {
            case TODAY -> "오늘";
            case THIS_WEEK -> "이번 주";
            case NEXT_WEEK -> "다음 주";
            case THIS_MONTH -> "이번 달";
            case LAST_MONTH -> "지난달";
            case LAST_14_DAYS -> "최근 14일";
            case LAST_3_MONTHS -> "최근 3개월";
        };
    }
}
