package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.ErrorResponseException;

import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachAskRequest.Context;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Day;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Period;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Ranking;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Scope;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Who;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 트레이너의 질문에서 날짜와 조회 대상, 금지 행위를 검사한 뒤 비식별화한 어휘로 도구를 계획한다.
 * 최대 세 조회를 검증한 후 서버에서 실행한다. 질문 원문, 이름, 식별자를 외부 모델에 전송하지 않는다.
 *
 * <p>역할·연결·동의를 읽기 전과 답하기 직전에 모두 확인하고, 도구들도 부를 때마다 스스로 다시 확인한다.
 * <br>트랜잭션을 열지 않는다. MariaDB 의 REPEATABLE READ 로 묶이면 뒤의 확인이 방금 커밋된 철회를 보지 못한다.
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachAskService {
    static final int MAX_QUESTION_LENGTH = 300;
    private static final int MAX_SUGGESTIONS = 3;

    /** 소문자 UUID. 대소문자만 다른 값이 DB 에서 같은 연결로 잡히지 않게 한다. */
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Pattern ANY_ID = Pattern.compile(ID, Pattern.CASE_INSENSITIVE);
    /** 앱 안의 화면 주소만. 바깥 주소나 "//host" 는 통과하지 못한다. */
    private static final Pattern APP_PATH = Pattern.compile("/(?:[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*)?"
        + "(?:\\?[A-Za-z0-9_=&-]+)?(?:#[A-Za-z0-9_-]+)?");

    private static final String UNAVAILABLE = "지금은 기록을 확인할 수 없어 답하지 않았어요. 해당 화면에서 직접 확인해 주세요.";
    private static final String UNKNOWN = "무엇을 물어보셨는지 알지 못했어요. PT, 일정, 출석, 운동, 식단, 체중 가운데 하나로 물어봐 주세요.";
    private static final String AMBIGUOUS = "여러 가지로 볼 수 있는 질문이에요. 아래에서 하나를 골라 물어봐 주세요.";
    private static final String NO_MEMBER = "회원을 한 명 먼저 선택한 뒤 다시 물어봐 주세요.";
    private static final String NOT_YET = "아직 오지 않은 기간이라 기록이 없어요. 지난 기간으로 물어봐 주세요.";
    private static final String SELECTED = "지금 선택한 회원 기준이에요. ";

    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerConsent consent;
    private final CoachRosterTools rosterTools;
    private final CoachHealthTools healthTools;
    private final CoachHelpTools helpTools;
    private final CoachIntentPlanner planner;

    @org.springframework.beans.factory.annotation.Value("${fit.trainer.help.semantic-enabled:false}")
    private boolean semanticEnabled;
    @org.springframework.beans.factory.annotation.Value("${fit.trainer.help.first-enabled:false}")
    private boolean firstEnabled;
    @Autowired(required = false)
    private CoachFirstPlanner firstPlanner;
    @Autowired(required = false)
    private CoachComposition composition;
    /** 아래 둘은 없을 수 있다. 없으면 다른 도구로 대신하지 않고 확인할 수 없다고 답한다. */
    private CoachRankingTools rankingTools;
    private CoachDayTools dayTools;

    @Autowired(required = false)
    void setRankingTools(CoachRankingTools rankingTools) {
        this.rankingTools = rankingTools;
    }

    @Autowired(required = false)
    void setDayTools(CoachDayTools dayTools) {
        this.dayTools = dayTools;
    }

    private enum Mode { LOCAL, AI, GUIDE, CLARIFY }

    /**
     * Where a question left this service. PLAN_* only says that the planner returned a plan or a refusal. Whether a model
     * really ran is on the planner's own line (modelRan).
     */
    private enum Exit {
        OUT_OF_SCOPE, DATE, NAMED, CHANGE, BLOCKED, GUIDE, NO_MEMBER, AMBIGUOUS, LOCAL_TOOL, PLAN_REFUSED, PLAN_HELD, PLAN_RUN
    }

    /** Words that make a comparison mean something other than "the lowest attendance" or "stalled weight" of the roster. */
    private static final Set<String> OTHER_COMPARISON = Set.of("안", "못", "없다", "말고", "제외", "다른", "높다", "많다",
        "최고", "최대", "잘", "이회원", "그회원", "이사람", "선택", "벤치", "벤치프레스", "프레스", "스쿼트", "데드리프트");

    /** Fixed words only. Never the question, an account or a link. */
    private static void route(Exit exit) {
        log.info("event=coach_route stage=ANSWER exit={}", exit);
    }

    /** 확인할 때의 상대와 권한·동의 세대. 끊겼다가 바로 이어져도 세대가 달라 같지 않다. */
    private record Party(String memberId, long trainerEpoch, long memberEpoch, OptionalLong sensitiveEpoch) {
    }

    /** Reject out-of-scope or private-data requests before any guide, query or planner call. */
    private static boolean outsideScope(String question) {
        return CoachQuestionBoundary.outside(question);
    }

    /** Expand a single relative day before classification. "내 일정" still means the coach's own agenda. */
    static String relativeDay(String text, LocalDate today) {
        var match = Pattern.compile("내일(?!정)").matcher(text);
        if (!match.find()) return text;
        int start = match.start();
        if (match.find() || text.matches(".*(?:요일|주말|이번\\s*주|다음\\s*주|오늘|어제|모레).*")) return text;
        LocalDate next = today.plusDays(1);
        String week = next.getDayOfWeek() == java.time.DayOfWeek.MONDAY ? "다음 주 " : "이번 주 ";
        return text.substring(0, start) + week + next.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.KOREAN)
            + text.substring(start + 2);
    }

    public CoachAskResponse ask(String userId, CoachAskRequest request) {
        if (JwtFilter.DEMO_USER_ID.equals(userId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        String linkId = request.linkId();
        // 연결이 필요 없는 질문이어도 남의 연결이나 끝난 연결을 보내면 거절한다.
        Party party = enter(userId, linkId, null);
        String question = request.question();
        if (question == null || question.isBlank() || question.length() > MAX_QUESTION_LENGTH) throw invalid();
        var history = CoachFirstGuard.history(request.history());
        Context context = request.context();
        if (context == null && !history.isEmpty()) context = history.getLast();
        Subject last = context == null ? null : Subject.of(context.topic());
        When lastPeriod = context == null ? null : When.of(context.period());
        // 우리가 답한 적이 없는 짝은 이어받지 않는다.
        if (last != null && !last.allows(lastPeriod)) throw invalid();
        if (outsideScope(question) || firstEnabled && CoachFirstGuard.forbidden(question)) {
            route(Exit.OUT_OF_SCOPE);
            return clarify("질문에 맞는 기능을 찾지 못했어요. 회원에게 허용받은 기록, PT 일정과 횟수, 앱 사용법만 안내할 수 있어요.",
                List.of(Topic.PT_BALANCE, Topic.AGENDA, Topic.GUIDE));
        }
        // A complete usage question can contain a verb such as "approve" without requesting a change.
        // Do not send incomplete, named or mixed questions through this path.
        boolean usage = CoachDocsQuery.title(question) != null;
        if (usage && !semanticEnabled) return localGuide(userId, linkId, question, true, party);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        String calendar = CoachCalendarLanguage.resolve(question, today);
        if (calendar == null) {
            route(Exit.DATE);
            return clarify("이번 주와 다음 주의 PT 일정만 조회할 수 있어요. 날짜 한 개를 지정해 주세요.",
                List.of(Topic.AGENDA));
        }
        String dated = relativeDay(calendar, today);
        CoachIntent intent = CoachIntent.read(dated, linkId != null, last, lastPeriod);

        if (semanticEnabled && intent.named() && !usage) {
            route(Exit.NAMED);
            return clarify("이름으로는 회원을 확인하지 않아요. 해당 회원을 선택한 뒤 이름 없이 다시 물어봐 주세요.", List.of());
        }
        // The planner reads every question that is safe to send, even one the server already understands. A request to
        // change something, or a comparison that calls someone by name, is never sent.
        boolean sendable = usage || intent.block() != CoachIntent.Block.CHANGE
            && !(intent.block() == CoachIntent.Block.COMPARE && CoachIntent.addresses(dated));
        if (semanticEnabled && sendable) {
            var first = firstEnabled && firstPlanner != null
                ? firstPlanner.plan(dated, linkId != null, last, lastPeriod, history) : null;
            var tools = !firstEnabled ? planner.interpret(dated, linkId != null, last, lastPeriod)
                : first == null ? null : first.tools();
            if (!party.equals(enter(userId, linkId, null))) throw notFound();
            if (tools != null) {
                CoachAskResponse held = tools.isEmpty() ? null : held(usage, dated, intent, tools);
                var response = held != null ? held : execute(userId, linkId, dated, intent, tools, last, lastPeriod,
                    party, first == null ? null : first.template());
                route(tools.isEmpty() ? Exit.PLAN_REFUSED : held != null || firstEnabled && "CLARIFY".equals(response.mode())
                    ? Exit.PLAN_HELD : Exit.PLAN_RUN);
                return response;
            }
        }
        if (usage) return localGuide(userId, linkId, question, true, party);
        if (intent.block() != null) {
            route(intent.block() == CoachIntent.Block.CHANGE ? Exit.CHANGE : Exit.BLOCKED);
            List<Subject> alternatives = intent.block().alternatives;
            return clarify(intent.block().message, alternatives.isEmpty() ? intent.subjects() : alternatives);
        }
        if (intent.ranking() != null) {
            route(Exit.LOCAL_TOOL);
            return rank(userId, linkId, intent);
        }
        if (intent.topics().isEmpty() || intent.topics().contains(Topic.GUIDE)) {
            return localGuide(userId, linkId, question, !intent.topics().isEmpty(), party);
        }
        // 무엇을 골라도 회원을 먼저 정해야 하면 이전 계약의 모델은 부르지 않는다.
        if (intent.topics().stream().allMatch(topic -> needsMember(topic, intent.who(), linkId))) {
            route(Exit.NO_MEMBER);
            return clarify(NO_MEMBER, intent.topics());
        }
        Topic topic = intent.certain() ? intent.topics().getFirst() : semanticEnabled ? null : plan(intent);
        route(topic == null ? Exit.AMBIGUOUS : Exit.LOCAL_TOOL);
        if (topic == null) return clarify(AMBIGUOUS, intent.topics());
        return answer(userId, linkId, intent, topic);
    }

    private CoachAskResponse localGuide(String userId, String linkId, String question, boolean asked, Party party) {
        route(Exit.GUIDE);
        CoachAskResponse help = guide(question, asked);
        if (!party.equals(enter(userId, linkId, null))) throw notFound();
        return help;
    }

    /**
     * What the server already knows about the question limits the plan. Returns the question to ask back, or null when the
     * plan may go on to the grounding checks. A usage question never opens a record, another lift is never answered with the
     * bench press, and a comparison we cannot make is never answered with a similar one.
     */
    private static CoachAskResponse held(boolean usage, String dated, CoachIntent intent,
                                         List<CoachIntentPlanner.Tool> tools) {
        if (tools.size() == 1 && tools.getFirst().subject() == Topic.GUIDE) return null;
        if (usage || intent.topics().contains(Topic.GUIDE)) return clarify(AMBIGUOUS, List.of(Topic.GUIDE));
        CoachIntent.Block block = intent.block();
        boolean comparable = tools.size() == 1 && tools.getFirst().subject() instanceof Ranking
            && CoachLexemes.read(dated).stream().noneMatch(OTHER_COMPARISON::contains);
        // Same-measure period comparisons still have to pass the clause-by-clause time and scope checks.
        comparable |= tools.size() == 2 && tools.getFirst().subject() == tools.getLast().subject()
            && tools.getFirst().period() != null && tools.getLast().period() != null
            && tools.getFirst().period() != tools.getLast().period()
            && !(tools.getFirst().subject() instanceof Ranking);
        return block == CoachIntent.Block.LIFT || block == CoachIntent.Block.COMPARE && !comparable
            ? clarify(block.message, block.alternatives) : null;
    }

    /** 복합 조회도 도구별로 권한을 재검증하고 결과가 바뀌면 내보내지 않는다. */
    private CoachAskResponse execute(String userId, String linkId, String dated, CoachIntent input,
                                     List<CoachIntentPlanner.Tool> tools, Subject last, When lastPeriod, Party party, String template) {
        if (tools.isEmpty()) return clarify(UNKNOWN, List.of());
        String source = dated;
        var terms = firstEnabled ? CoachFirstPlanner.terms(dated, last != null) : CoachLexemes.read(dated);
        boolean typed = firstEnabled && CoachPrivateSlots.restricted(terms);
        boolean partial = firstEnabled && (typed || CoachSpeech.uncertain(terms));
        boolean guideOnly = tools.size() == 1 && tools.getFirst().subject() == Topic.GUIDE;
        if (partial && !guideOnly && !CoachLocalCondition.bounded(source, linkId, input, tools)) {
            return clarify("조건을 정확히 확인하지 못했어요. 조회할 항목과 기간을 하나씩 알려 주세요.", input.subjects());
        }
        if (tools.stream().anyMatch(tool -> tool.subject() == Topic.GUIDE)) {
            if (tools.size() != 1) return clarify(AMBIGUOUS, List.of());
            var help = guide(dated, true);
            if (!party.equals(enter(userId, linkId, null))) throw notFound();
            if (firstEnabled && composition != null && "GUIDE".equals(help.mode())) {
                var rendered = composition.render("STEPS", List.of(help), help);
                if (!party.equals(enter(userId, linkId, null))) throw notFound();
                return rendered;
            }
            return help;
        }
        if (firstEnabled && CoachLexemes.read(dated).isEmpty()) {
            dated = terms.stream().filter(w -> !CoachPrivateSlots.privateTerm(w)
                && !w.startsWith("미확인")).collect(java.util.stream.Collectors.joining(" "));
        }
        final var grounded = terms;
        var asked = tools.stream().map(CoachIntentPlanner.Tool::subject).distinct().toList();
        List<CoachToolPeriods.Step> steps;
        if (tools.size() == 1) {
            var subject = asked.getFirst();
            // 두 가지를 물었는데 도구가 하나면 나머지를 말없이 빼고 답하지 않는다.
            if (!CoachGrounding.permits(terms, subject, last, input.who())
                || CoachToolPeriods.omits(dated, subject, input, linkId != null)) return clarify(AMBIGUOUS, input.subjects());
            When period = input.period() != null ? input.period() : tools.getFirst().period();
            if (period == null) period = subject.usual();
            if (!subject.allows(period) || !CoachGrounding.period(terms, period, input, false, lastPeriod, subject)) {
                return clarify(CoachIntent.Block.PERIOD.message, asked);
            }
            steps = List.of(new CoachToolPeriods.Step(subject, period, input.who()));
        } else {
            var plan = CoachToolPeriods.plan(dated, LocalDate.now(ZoneId.of("Asia/Seoul")), tools, input, last, lastPeriod,
                linkId != null);
            if (plan.refusal() == CoachToolPeriods.Refusal.PERIOD) return clarify(CoachIntent.Block.PERIOD.message, asked);
            if (plan.refusal() != null || plan.steps().stream().anyMatch(
                step -> !CoachGrounding.permits(grounded, step.subject(), last, step.who()))) {
                return clarify(AMBIGUOUS, input.subjects());
            }
            steps = plan.steps();
        }
        var requests = new java.util.ArrayList<Supplier<CoachAskResponse>>();
        var distinct = new java.util.HashSet<CoachIntentPlanner.Tool>();
        for (var step : steps) {
            var subject = step.subject();
            var period = step.period();
            if (!subject.allows(period) || !distinct.add(new CoachIntentPlanner.Tool(subject, period))) {
                return clarify(CoachIntent.Block.PERIOD.message, List.of(subject));
            }
            var ranking = subject instanceof Ranking r ? r : null;
            var intent = new CoachIntent(subject instanceof Topic t ? List.of(t) : List.of(), false,
                input.concepts(), period, step.who(), false, null, ranking);
            if (subject instanceof Topic topic) {
                if (needsMember(topic, intent.who(), linkId)) return clarify(NO_MEMBER, List.of(topic));
                if (period == Period.NEXT_WEEK && !topic.future()) return clarify(NOT_YET, List.of(topic));
                requests.add(() -> {
                    var part = answer(userId, linkId, intent, topic);
                    return partial ? CoachLocalCondition.explain(source, part, typed && tools.size() == 1) : part;
                });
            } else {
                requests.add(() -> rank(userId, linkId, intent));
            }
        }
        var parts = requests.stream().map(Supplier::get).toList();
        // Re-read each independently permissioned part after the others. Never return stale content on change.
        if (parts.size() > 1 && !parts.equals(requests.stream().map(Supplier::get).toList())) throw notFound();
        if (!party.equals(enter(userId, linkId, null))) throw notFound();
        if (firstEnabled && parts.size() > 1) {
            for (var part : parts) {
                if (!"AI".equals(part.mode()) && !"LOCAL".equals(part.mode())) return part;
            }
            var fallback = CoachTemplate.compose(template, parts);
            if (composition == null) return fallback;
            var rendered = composition.render(template, parts, fallback);
            if (!parts.equals(requests.stream().map(Supplier::get).toList())
                || !party.equals(enter(userId, linkId, null))) throw notFound();
            return rendered;
        }
        var end = parts.getLast();
        var answers = new java.util.ArrayList<String>();
        var rows = new java.util.ArrayList<Row>();
        boolean dates = steps.stream().filter(step -> step.subject() != Topic.PT_BALANCE).count() > 1;
        for (int i = 0; i < parts.size(); i++) {
            var part = parts.get(i);
            String title = parts.size() == 1 ? null : CoachToolPeriods.title(steps.get(i), linkId != null);
            // 기간이 있는 답이 둘 이상이거나, 값 없이 못 읽었다고만 한 답이면 무엇의 언제 답인지 앞에 적는다.
            answers.add(title != null && (dates || part.rows().isEmpty()) ? "[" + title + "] " + part.answer() : part.answer());
            for (Row row : part.rows()) rows.add(title == null ? row : new Row(title + " · " + row.label(), row.value()));
        }
        return new CoachAskResponse(String.join("\n\n", answers), end.topic(), end.period(), Mode.AI.name(),
            parts.stream().flatMap(part -> part.sources().stream()).distinct().toList(), List.copyOf(rows), end.suggestions());
    }

    private Topic plan(CoachIntent intent) {
        try {
            String selected = planner.select(intent.concepts().stream().map(Enum::name).toList(),
                intent.topics().stream().map(Enum::name).toList());
            return intent.topics().stream().filter(topic -> topic.name().equals(selected)).findFirst().orElse(null);
        } catch (RuntimeException e) {
            // 한도 초과나 연결 실패여도 되물으면 된다. 원인 메시지는 남기지 않는다.
            log.warn("event=coach_planner_failed type={}", e.getClass().getSimpleName());
            return null;
        }
    }

    private CoachAskResponse answer(String userId, String linkId, CoachIntent intent, Topic topic) {
        if (needsMember(topic, intent.who(), linkId)) return clarify(NO_MEMBER, List.of(topic));
        When period = intent.periodFor(topic);
        if (period == Period.NEXT_WEEK && !topic.future()) return clarify(NOT_YET, List.of(topic));

        boolean member = topic.scope == Scope.MEMBER
            || topic.scope == Scope.AGENDA && intent.who() != Who.EVERYONE && intent.who() != Who.TRAINER;
        String target = member ? linkId : null;
        return read(userId, linkId, target == null ? null : topic, topic, period, intent.certain() ? Mode.LOCAL : Mode.AI,
            target != null && intent.named() ? SELECTED : "", () -> {
                if (period instanceof Day) return registered(dayTools).answer(userId, target, period.name());
                return topic.health && topic != Topic.WORKOUT_DATES
                    ? healthTools.answer(userId, target, topic.name(), period.name())
                    : rosterTools.answer(userId, target, topic.name(), period.name());
            });
    }

    /** 회원 전체를 비교한다. 고른 회원은 도구에 넘기지 않으며, 회원마다의 동의는 도구가 확인한다. */
    private CoachAskResponse rank(String userId, String linkId, CoachIntent intent) {
        Ranking ranking = intent.ranking();
        When period = intent.periodFor(ranking);
        if (!ranking.allows(period)) return clarify(NOT_YET, List.of(ranking));
        return read(userId, linkId, null, ranking, period, Mode.LOCAL, "",
            () -> registered(rankingTools).answer(userId, ranking.name(), period.name()));
    }

    private static <T> T registered(T tool) {
        if (tool == null) throw new IllegalStateException("tool is not registered");
        return tool;
    }

    /** consented 는 고른 회원의 기록을 읽을 때만 있다. basis 는 답 앞에 붙이는 기준이다. */
    private CoachAskResponse read(String userId, String linkId, Topic consented, Subject subject, When period, Mode mode,
                                  String basis, Supplier<CoachToolResult> tool) {
        Party party = enter(userId, linkId, consented);
        CoachToolResult result = call(subject.name(), tool);
        // 읽는 사이 끝난 역할, 연결, 동의의 답은 이미 만들었어도 내보내지 않는다.
        if (!party.equals(enter(userId, linkId, consented))) throw notFound();

        if (result == null) return response(UNAVAILABLE, subject, period, mode, List.of(), List.of(), List.of());
        return response(basis + result.answer(), subject, period, mode, result.sources(), result.rows(),
            result.suggestions());
    }

    /** 한 회원을 물었는데 고른 회원이 없거나, 고른 한 회원의 기록으로 답할 수 없는 "누가"를 물은 경우. */
    private static boolean needsMember(Topic topic, Who who, String linkId) {
        return topic.scope == Scope.MEMBER && (linkId == null || who == Who.EVERYONE)
            || topic.scope == Scope.AGENDA && linkId == null && who == Who.ONE;
    }

    /** 사용법을 물었으면 근거가 없다는 답도 그대로 준다. 뜻을 모르는 질문은 근거가 있을 때만 안내로 답한다. */
    private CoachAskResponse guide(String question, boolean asked) {
        CoachToolResult result = call(Topic.GUIDE.name(), () -> helpTools.answer(question));
        String title = result != null && result.sources().isEmpty() ? CoachDocsQuery.title(question) : null;
        if (title != null) {
            // 같은 뜻을 설명하는 안내가 하나면 그 제목으로 다시 묻는다. 꺼져 있는 안내면 근거가 없다는 처음 답을 그대로 둔다.
            CoachToolResult named = call(Topic.GUIDE.name(), () -> helpTools.answer(title));
            if (CoachDocsQuery.answers(named, title)) result = named;
        }
        if (!asked && (result == null || result.sources().isEmpty())) {
            return clarify(UNKNOWN, List.of(Topic.AGENDA, Topic.PT_UNSCHEDULED, Topic.INACTIVE));
        }
        if (result == null) {
            return response("지금은 안내를 확인할 수 없어요. 잠시 뒤 다시 물어봐 주세요.", Topic.GUIDE, Topic.GUIDE.usual,
                Mode.GUIDE, List.of(), List.of(), List.of());
        }
        return response(result.answer(), Topic.GUIDE, Topic.GUIDE.usual, Mode.GUIDE, result.sources(), result.rows(),
            result.suggestions());
    }

    /** 읽지 못했거나 내보낼 수 없는 답이면 null. 거절은 "자료 없음"으로 바꾸지 않고, 이유도 알리지 않는다. */
    private CoachToolResult call(String topic, Supplier<CoachToolResult> tool) {
        try {
            return clean(tool.get());
        } catch (AccountAccessException e) {
            throw e;
        } catch (BusinessException e) {
            if (denied(e.getErrorCode().getStatus().value())) throw notFound();
            return failed(topic, e);
        } catch (ErrorResponseException e) {
            if (denied(e.getStatusCode().value())) throw notFound();
            return failed(topic, e);
        } catch (RuntimeException e) {
            return failed(topic, e);
        }
    }

    private static boolean denied(int status) {
        return status == 403 || status == 404;
    }

    /** 원인 메시지에는 기록이 섞일 수 있어 종류만 남긴다. */
    private static CoachToolResult failed(String topic, RuntimeException e) {
        log.warn("event=coach_tool_failed topic={} type={}", topic, e.getClass().getSimpleName());
        return null;
    }

    /** 식별자가 섞인 답은 통째로 버린다. 출처는 앱 안의 화면 주소만 남긴다. */
    private static CoachToolResult clean(CoachToolResult result) {
        Stream<String> texts = Stream.of(Stream.of(result.answer()), result.suggestions().stream(),
            result.rows().stream().flatMap(row -> Stream.of(row.label(), row.value())),
            result.sources().stream().map(Source::title)).flatMap(each -> each);
        if (result.answer().isBlank() || texts.anyMatch(text -> ANY_ID.matcher(text).find())) {
            throw new IllegalStateException("unusable tool result");
        }
        List<Source> sources = result.sources().stream().filter(source -> APP_PATH.matcher(source.path()).matches()
            && !ANY_ID.matcher(source.path()).find()).toList();
        return new CoachToolResult(result.answer(), sources, result.rows(), result.suggestions());
    }

    /**
     * 트레이너가 아니거나 자기 샌드박스 밖의 요청이면 403, 남의 연결·끝난 연결·없는 동의는 모두 같은 404 다. topic 은 고른 회원의
     * 기록을 읽을 때만 넘기며, 건강 기록이면 민감정보 동의까지 확인한다.
     */
    private Party enter(String userId, String linkId, Topic topic) {
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long trainerEpoch = access.epoch(userId);
        access.requireTrainer(userId);
        if (access.outsideOwnSandbox(userId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        if (linkId == null) return new Party(null, trainerEpoch, TrainerAccess.NO_EPOCH, OptionalLong.empty());
        if (!linkId.matches(ID) || !links.active(linkId) || !userId.equals(links.trainerId(linkId))) throw notFound();
        String memberId = links.memberId(linkId);
        long memberEpoch = access.epoch(memberId);
        if (access.separatedBySandbox(userId, memberId)) throw notFound();
        OptionalLong sensitiveEpoch = OptionalLong.empty();
        if (topic != null) {
            if (topic.health) sensitiveEpoch = consent.sensitiveEpoch(memberId);
            if (topic.health ? sensitiveEpoch.isEmpty() : !consent.serviceAllowed(memberId)) throw notFound();
        }
        return new Party(memberId, trainerEpoch, memberEpoch, sensitiveEpoch);
    }

    /** 되물을 때는 다음 질문에 이어지지 않도록 언제나 UNKNOWN 이다. */
    private static CoachAskResponse clarify(String message, List<? extends Subject> subjects) {
        return response(message, Topic.UNKNOWN, Topic.UNKNOWN.usual, Mode.CLARIFY, List.of(), List.of(),
            subjects.stream().map(Subject::sample).toList());
    }

    private static CoachAskResponse response(String answer, Subject subject, When period, Mode mode, List<Source> sources,
                                             List<Row> rows, List<String> suggestions) {
        return new CoachAskResponse(answer, subject.name(), period.name(), mode.name(), sources, rows,
            suggestions.stream().limit(MAX_SUGGESTIONS).toList());
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }
}
