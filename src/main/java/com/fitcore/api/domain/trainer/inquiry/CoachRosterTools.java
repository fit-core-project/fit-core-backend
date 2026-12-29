package com.fitcore.api.domain.trainer.inquiry;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.membership.Membership;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.Summary;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * PT 와 회원 명단에 대한 정해진 질문에 답한다. 읽기만 하고, 질문·답·식별자를 저장하거나 로그로 남기지 않는다.
 *
 * <p>로그인, 역할, 연결, 동의를 부를 때마다 읽기 전과 답하기 직전에 확인한다. 읽는 사이 끝난 연결은 답에서 빠진다.
 * <br>트랜잭션을 열지 않는다. MariaDB 의 REPEATABLE READ 로 묶이면 뒤의 확인이 방금 커밋된 철회를 보지 못한다.
 *
 * <p>회원 수와 관계없이 쿼리 수가 같다. 명단은 MembershipService 가 권한까지 한 번에 확인해 주고, 나머지는 연결 ID 로 모아
 * 읽는다. 기능이 꺼져 있거나 읽지 못하면 0 이 아니라 확인할 수 없다고 답한다.
 */
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
public class CoachRosterTools {
    /** 한 답에 보여 줄 목록의 최대 길이. 넘으면 전체 수와 함께 일부만 보여 준다고 알린다. */
    static final int MAX_ROWS = 30;
    /** ShareNotice.VERSION 은 공유 패키지 밖에서 볼 수 없다. 두 값이 같은지는 테스트가 확인한다. */
    static final String SHARE_NOTICE = "trainer-share-v2";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 소문자 UUID. 대소문자만 다른 값이 DB 에서 같은 연결로 잡히지 않게 한다. */
    private static final String LINK_ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final int CHUNK = 500;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd (E)", Locale.KOREAN);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private static final Source CALENDAR = new Source("PT 캘린더의 확정·대기 예약", "/pt-calendar");
    private static final Source LESSONS = new Source("PT 수업 관리의 등록·수업 기록", "/pt-calendar");
    private static final Source SHARES = new Source("회원이 공유한 운동 기록", "/trainer/shares");
    private static final Source MEMBERS = new Source("지금 연결된 회원 목록", "/trainer/members");
    private static final String SHARED_ONLY = " 공유한 기록만 집계했고, 공유가 끝난 기록은 빠져 있어요.";

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerConsent consent;
    private final MembershipService memberships;
    private final ObjectProvider<PtAppointmentService> calendar;
    private final ObjectProvider<PtSessionService> sessions;
    private final NamedParameterJdbcTemplate jdbc;
    private final boolean sharingEnabled;

    private Clock clock = Clock.system(KST);

    CoachRosterTools(SecurityUtils securityUtils, TrainerAccess access, TrainerLinks links, TrainerConsent consent,
                     MembershipService memberships, ObjectProvider<PtAppointmentService> calendar,
                     ObjectProvider<PtSessionService> sessions, NamedParameterJdbcTemplate jdbc,
                     @Value("${fit.trainer.sharing-enabled:false}") boolean sharingEnabled) {
        this.securityUtils = securityUtils;
        this.access = access;
        this.links = links;
        this.consent = consent;
        this.memberships = memberships;
        this.calendar = calendar;
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.sharingEnabled = sharingEnabled;
    }

    private enum Scope { MEMBER, ROSTER, EITHER }

    private enum Topic {
        PT_BALANCE(Scope.MEMBER, "이번 달 PT 출석 알려줘", "다음 주 PT 일정 알려줘"),
        PT_UNSCHEDULED(Scope.ROSTER, "이번 주 내 일정 알려줘", "최근 14일 활동이 없는 회원 알려줘"),
        INACTIVE(Scope.ROSTER, "다음 주 PT가 안 잡힌 회원 알려줘", "이번 주 내 일정 알려줘"),
        AGENDA(Scope.EITHER, "다음 주 PT가 안 잡힌 회원 알려줘", "오늘 일정 알려줘"),
        ATTENDANCE(Scope.MEMBER, "남은 PT 횟수 알려줘", "지난달 PT 출석 알려줘"),
        WORKOUT_DATES(Scope.MEMBER, "이번 달 PT 출석 알려줘", "지난달 운동한 날 알려줘");

        private final Scope scope;
        private final List<String> suggestions;

        Topic(Scope scope, String... suggestions) {
            this.scope = scope;
            this.suggestions = List.of(suggestions);
        }
    }

    private enum Period {
        TODAY("오늘"), THIS_WEEK("이번 주"), NEXT_WEEK("다음 주"), THIS_MONTH("이번 달"), LAST_MONTH("지난달"),
        LAST_14_DAYS("최근 14일"), LAST_3_MONTHS("최근 3개월");

        private final String label;

        Period(String label) {
            this.label = label;
        }

        /** 한 주는 월요일부터 일요일까지다. 최근 기간은 오늘을 포함해 센다. */
        Window window(LocalDate today) {
            LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate first = today.withDayOfMonth(1);
            return switch (this) {
                case TODAY -> new Window(label, today, today);
                case THIS_WEEK -> new Window(label, monday, monday.plusDays(6));
                case NEXT_WEEK -> new Window(label, monday.plusWeeks(1), monday.plusDays(13));
                case THIS_MONTH -> new Window(label, first, first.plusMonths(1).minusDays(1));
                case LAST_MONTH -> new Window(label, first.minusMonths(1), first.minusDays(1));
                case LAST_14_DAYS -> new Window(label, today.minusDays(13), today);
                case LAST_3_MONTHS -> new Window(label, today.minusMonths(3).plusDays(1), today);
            };
        }
    }

    /** KST 날짜이고 from 과 to 를 모두 포함한다. */
    private record Window(String label, LocalDate from, LocalDate to) {
        /** 이미 일어난 일만 세는 질문은 오늘까지만 본다. 아직 시작하지 않은 기간이면 from 이 to 보다 뒤다. */
        Window until(LocalDate today) {
            return to.isAfter(today) ? new Window(label, from, today) : this;
        }

        boolean notStarted() {
            return from.isAfter(to);
        }

        Row row() {
            return new Row("기간", from + " ~ " + to);
        }
    }

    /** 확인할 때의 상대와 권한·동의 세대. 끊겼다가 바로 이어져도 세대가 달라 같지 않다. 명단 질문이면 memberId 가 없다. */
    private record Party(long trainerEpoch, String memberId, long memberEpoch, OptionalLong sensitiveEpoch) {
    }

    /** 한 번의 질문. now 는 KST 이고, 자정을 넘기며 읽어도 날짜가 섞이지 않게 한 번만 읽는다. */
    private record Question(String trainerId, long trainerEpoch, String linkId, Topic topic, Window window,
                            LocalDateTime now) {
        LocalDate today() {
            return now.toLocalDate();
        }
    }

    /** 확정이거나 수락을 기다리는 예약 한 건. */
    private record Lesson(String id, String linkId, LocalDateTime start, LocalDateTime end, boolean confirmed) {
        /** 시작 시각이 지난 제안은 확정될 수 없으므로 잡힌 일정이 아니다. */
        boolean booked(LocalDateTime now) {
            return confirmed || start.isAfter(now);
        }

        boolean finished(LocalDateTime now) {
            return confirmed && !end.isAfter(now);
        }
    }

    private record SharedWorkout(String linkId, String shareId, LocalDate date) {
    }

    /** links 는 지금 이 트레이너에게 기록을 제공하기로 한 회원의 연결이다. */
    private record Shared(Set<String> links, Set<SharedWorkout> workouts) {
    }

    /**
     * @param trainerId 로그인한 트레이너 본인이어야 한다.
     * @param linkId    지금 고른 회원. 명단 질문에서는 쓰지 않고, AGENDA 에서 null 이면 트레이너의 전체 일정이다.
     * @throws BusinessException 모르는 주제·기간이나 고르지 않은 회원은 400, 볼 수 없는 연결은 이유와 관계없이 404
     */
    public CoachToolResult answer(String trainerId, String linkId, String topic, String period) {
        Topic asked = named(Topic.values(), topic);
        Period range = named(Period.values(), period);
        String selected = asked.scope == Scope.ROSTER ? null : linkId;
        if (asked.scope == Scope.MEMBER && selected == null) throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        return answer(trainerId, selected, asked, range::window);
    }

    /**
     * 하루의 PT 일정. 날짜만 CoachDayTools 가 정하고 권한, 조회, 문구는 AGENDA 와 같다.
     *
     * @param linkId null 이면 트레이너의 전체 일정이다.
     * @param day    KST 오늘을 받아 물어본 날짜를 준다. 오늘은 여기서 한 번만 읽은 값이라 자정을 넘겨도 어긋나지 않는다.
     */
    CoachToolResult agendaOn(String trainerId, String linkId, String label, UnaryOperator<LocalDate> day) {
        return answer(trainerId, linkId, Topic.AGENDA, today -> {
            LocalDate date = day.apply(today);
            return new Window(label, date, date);
        });
    }

    private CoachToolResult answer(String trainerId, String selected, Topic asked, Function<LocalDate, Window> range) {
        Party party = enter(trainerId, selected, asked);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), KST);
        Question question = new Question(trainerId, party.trainerEpoch(), selected, asked,
            range.apply(now.toLocalDate()), now);
        CoachToolResult result = switch (asked) {
            case PT_BALANCE -> balance(question);
            case PT_UNSCHEDULED -> unscheduled(question);
            case INACTIVE -> inactive(question);
            case AGENDA -> selected == null ? trainerAgenda(question) : memberAgenda(question);
            case ATTENDANCE -> attendance(question);
            case WORKOUT_DATES -> workoutDates(question);
        };
        if (!party.equals(enter(trainerId, selected, asked))) throw notFound();
        return result;
    }

    // ---------------------------------------------------------------- 권한

    private Party enter(String trainerId, String linkId, Topic topic) {
        if (trainerId == null || !trainerId.equals(currentUserId()) || JwtFilter.DEMO_USER_ID.equals(trainerId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long trainerEpoch = access.epoch(trainerId);
        access.requireTrainer(trainerId);
        if (access.outsideOwnSandbox(trainerId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        if (linkId == null) return new Party(trainerEpoch, null, TrainerAccess.NO_EPOCH, OptionalLong.empty());

        if (!linkId.matches(LINK_ID) || !links.active(linkId) || !trainerId.equals(links.trainerId(linkId))) {
            throw notFound();
        }
        String memberId = links.memberId(linkId);
        long memberEpoch = access.epoch(memberId);
        if (access.separatedBySandbox(trainerId, memberId)) throw notFound();
        // 운동 기록은 건강정보라 민감정보 동의까지, PT 는 서비스 동의만 필요하다.
        boolean health = topic == Topic.WORKOUT_DATES;
        OptionalLong sensitiveEpoch = health ? consent.sensitiveEpoch(memberId) : OptionalLong.empty();
        if (health ? sensitiveEpoch.isEmpty() : !consent.serviceAllowed(memberId)) throw notFound();
        return new Party(trainerEpoch, memberId, memberEpoch, sensitiveEpoch);
    }

    private String currentUserId() {
        try {
            return securityUtils.getCurrentUserId();
        } catch (IllegalStateException e) {
            return null; // 로그인 정보가 없는 스레드
        }
    }

    /**
     * 지금 볼 수 있는 회원만, 최근 연결부터. 양쪽 역할과 epoch, 승인, 열린 연결, 서비스 동의를 쿼리 하나로 확인한 결과이며
     * linkId 는 그것이 모두 유효할 때만 있다. 한 번 끝난 연결 ID 는 다시 유효해지지 않는다.
     */
    private List<Membership> roster() {
        return memberships.members().stream().filter(member -> member.linkId() != null).toList();
    }

    /** 읽는 사이 끝난 연결을 뺀다. 그 사이 새로 연결된 회원은 자료를 읽지 않았으므로 넣지 않는다. */
    private List<Membership> stillConnected(List<Membership> before) {
        Set<String> now = linkIds(roster());
        return before.stream().filter(member -> now.contains(member.linkId())).toList();
    }

    private static Set<String> linkIds(List<Membership> members) {
        return members.stream().map(Membership::linkId).collect(Collectors.toSet());
    }

    // ---------------------------------------------------------------- 회원 한 명

    private CoachToolResult balance(Question question) {
        PtSessionService ledger = sessions.getIfAvailable();
        Summary summary = ledger == null ? null : read(() -> ledger.summary(question.linkId()));
        if (summary == null) return unavailable(question, "PT 횟수를 확인할 수 없어요. PT 캘린더에서 직접 확인해 주세요.", LESSONS);
        List<Row> rows = new ArrayList<>(List.of(
            new Row("잔여", summary.remaining() == null ? "미등록" : summary.remaining() + "회"),
            new Row("등록", summary.registered() == null ? "미등록" : summary.registered() + "회"),
            new Row("완료", summary.completed() + "회"),
            new Row("차감", summary.deducted() + "회"),
            new Row("앞으로 확정된 예약", summary.futureConfirmed() + "건")));
        String text = summary.remaining() == null
            ? "등록한 PT 횟수가 없어 남은 횟수를 계산할 수 없어요."
            : "지금 남은 PT는 " + summary.remaining() + "회예요. 예약만으로는 차감하지 않아요.";
        if (summary.registered() != null && summary.remaining() != null) {
            text += " 등록 %d회에서 %d회를 차감해 %d회 남았어요. 완료한 수업은 %d회예요."
                .formatted(summary.registered(), summary.deducted(), summary.remaining(), summary.completed());
        }
        if (summary.unprocessedCount() > 0) {
            rows.add(new Row("결과 미기록 수업", summary.unprocessedCount() + "건"));
            text += " 결과를 기록하지 않은 수업이 " + summary.unprocessedCount() + "건 있어 기록하면 달라질 수 있어요.";
        }
        return result(question, text, rows, LESSONS);
    }

    /** PT 출석이다. 결과를 기록하지 않은 수업은 불참으로 세지 않고, 회원의 개인 운동도 섞지 않는다. */
    private CoachToolResult attendance(Question question) {
        Window window = question.window().until(question.today());
        if (window.notStarted()) return notYet(question);
        Set<String> link = Set.of(question.linkId());
        List<Lesson> lessons = lessons(question, link, window);
        Map<String, String> outcomes = lessons == null || sessions.getIfAvailable() == null
            ? null : outcomes(question, link, window);
        if (outcomes == null) return unavailable(question, "PT 출석을 확인할 수 없어요. PT 캘린더에서 직접 확인해 주세요.", LESSONS);

        long completed = outcomes.values().stream().filter("COMPLETED"::equals).count();
        long absent = outcomes.size() - completed;
        long unrecorded = lessons.stream()
            .filter(lesson -> lesson.finished(question.now()) && !outcomes.containsKey(lesson.id())).count();
        List<Row> rows = new ArrayList<>(List.of(window.row(), new Row("완료", completed + "회"),
            new Row("불참", absent + "회"), new Row("결과 미기록", unrecorded + "회")));
        if (outcomes.isEmpty()) {
            return result(question, window.label() + " 완료나 불참으로 기록한 PT 수업이 없어 출석률을 계산할 수 없어요."
                + (unrecorded > 0 ? " 결과를 기록하지 않은 수업이 " + unrecorded + "회 있어요." : ""), rows, LESSONS);
        }
        rows.add(new Row("출석률 (기록한 수업 기준)", Math.round(100.0 * completed / outcomes.size()) + "%"));
        return result(question, window.label() + " PT는 완료 " + completed + "회, 불참 " + absent + "회예요."
            + (unrecorded > 0 ? " 결과를 기록하지 않은 " + unrecorded + "회는 출석률에서 뺐어요." : ""), rows, LESSONS);
    }

    private CoachToolResult workoutDates(Question question) {
        Window window = question.window().until(question.today());
        if (window.notStarted()) return notYet(question);
        Set<String> link = Set.of(question.linkId());
        Shared first = shared(question, link, window);
        // 읽는 사이 멈춘 공유는 이미 읽었어도 뺀다.
        Shared again = first == null ? null : shared(question, link, window);
        if (again == null) return unavailable(question, "지금은 공유 기록을 확인할 수 없어요.", SHARES);
        Set<LocalDate> dates = first.workouts().stream().filter(again.workouts()::contains)
            .map(SharedWorkout::date).collect(Collectors.toCollection(TreeSet::new));
        if (dates.isEmpty()) {
            return result(question, window.label() + " 지금 공유 중인 완료 운동 기록이 없어 셀 수 없어요."
                + " 운동을 하지 않았다는 뜻은 아니에요.", List.of(window.row()), SHARES);
        }
        List<Row> rows = new ArrayList<>(List.of(window.row(), new Row("운동한 날", dates.size() + "일")));
        dates.stream().limit(MAX_ROWS).forEach(date -> rows.add(new Row(DAY.format(date), "완료한 운동")));
        return result(question, window.label() + " 공유한 완료 운동은 " + dates.size() + "일이에요." + SHARED_ONLY
            + capped(dates.size()), rows, SHARES);
    }

    private CoachToolResult memberAgenda(Question question) {
        return agenda(question, lessons(question, Set.of(question.linkId()), question.window()), Map.of());
    }

    // ---------------------------------------------------------------- 명단 전체

    private CoachToolResult trainerAgenda(Question question) {
        List<Membership> before = roster();
        List<Lesson> lessons = lessons(question, linkIds(before), question.window());
        Map<String, String> names = stillConnected(before).stream()
            .collect(Collectors.toMap(Membership::linkId, Membership::partnerAlias));
        return agenda(question, lessons == null ? null
            : lessons.stream().filter(lesson -> names.containsKey(lesson.linkId())).toList(), names);
    }

    /** @param names 회원을 고르지 않았을 때만 회원의 별칭을 함께 보여 준다. */
    private CoachToolResult agenda(Question question, List<Lesson> lessons, Map<String, String> names) {
        if (lessons == null) {
            return unavailable(question, "PT 일정을 확인할 수 없어요. PT 캘린더에서 직접 확인해 주세요.", CALENDAR);
        }
        Window window = question.window();
        List<Lesson> booked = lessons.stream().filter(lesson -> lesson.booked(question.now())).toList();
        List<Row> rows = new ArrayList<>(List.of(window.row()));
        booked.stream().limit(MAX_ROWS).forEach(lesson -> {
            String status = lesson.confirmed() ? "확정" : "수락 대기";
            String name = names.get(lesson.linkId());
            rows.add(new Row(DAY.format(lesson.start()) + " " + TIME.format(lesson.start()) + "~" + TIME.format(lesson.end()),
                name == null ? status : name + " · " + status));
        });
        long confirmed = booked.stream().filter(Lesson::confirmed).count();
        return result(question, booked.isEmpty()
            ? window.label() + " 확정되거나 수락을 기다리는 PT 일정이 없어요."
            : window.label() + " PT는 확정 " + confirmed + "건, 수락 대기 " + (booked.size() - confirmed) + "건이에요."
                + capped(booked.size()), rows, CALENDAR);
    }

    /** 확정도 수락 대기도 없는 회원. */
    private CoachToolResult unscheduled(Question question) {
        List<Membership> before = roster();
        List<Lesson> lessons = lessons(question, linkIds(before), question.window());
        if (lessons == null) {
            return unavailable(question, "PT 일정을 확인할 수 없어요. PT 캘린더에서 직접 확인해 주세요.", CALENDAR);
        }
        Set<String> booked = lessons.stream().filter(lesson -> lesson.booked(question.now())).map(Lesson::linkId)
            .collect(Collectors.toSet());
        List<Membership> members = stillConnected(before);
        if (members.isEmpty()) return noMembers(question);
        List<Membership> open = members.stream().filter(member -> !booked.contains(member.linkId())).toList();
        Window window = question.window();
        List<Row> rows = new ArrayList<>(List.of(window.row()));
        open.stream().limit(MAX_ROWS).forEach(member -> rows.add(new Row(member.partnerAlias(), "PT 일정 없음")));
        return result(question, "연결된 회원 " + members.size() + "명 가운데 " + window.label()
            + " 확정되거나 수락을 기다리는 PT가 없는 회원은 " + open.size() + "명이에요." + capped(open.size()),
            rows, CALENDAR, MEMBERS);
    }

    /**
     * 활동의 근거는 지금 공유 중인 완료 운동과, 불참으로 기록하지 않은 끝난 PT 다. 기록을 제공하기로 한 회원만 활동이 없다고
     * 말한다. 나머지는 활동하지 않은 것과 구분할 수 없으므로 누구인지 밝히지 않고 수만 알린다.
     */
    private CoachToolResult inactive(Question question) {
        Window window = question.window().until(question.today());
        if (window.notStarted()) return notYet(question);
        List<Membership> before = roster();
        Set<String> linkIds = linkIds(before);
        Shared first = shared(question, linkIds, window);
        Set<String> attended = first == null ? null : attended(question, linkIds, window);
        Shared again = attended == null ? null : shared(question, linkIds, window);
        // PT 기능이 꺼져 있으면 PT 는 읽지 않았으므로 근거나 출처로 말하지 않는다.
        boolean lessonsRead = calendar.getIfAvailable() != null;
        Source[] sources = lessonsRead ? new Source[] {SHARES, CALENDAR} : new Source[] {SHARES};
        if (again == null) return unavailable(question, "지금은 회원의 활동을 확인할 수 없어요.", sources);

        Set<String> active = new HashSet<>(attended);
        first.workouts().forEach(workout -> active.add(workout.linkId()));
        again.workouts().forEach(workout -> active.add(workout.linkId()));
        List<Membership> members = stillConnected(before);
        if (members.isEmpty()) return noMembers(question);
        List<Membership> quiet = members.stream().filter(member -> !active.contains(member.linkId())).toList();
        List<Membership> listed = quiet.stream()
            .filter(member -> first.links().contains(member.linkId()) && again.links().contains(member.linkId())).toList();
        int unknown = quiet.size() - listed.size();

        List<Row> rows = new ArrayList<>(List.of(window.row()));
        listed.stream().limit(MAX_ROWS).forEach(member -> {
            LocalDate connected = member.createdAt().atZone(KST).toLocalDate();
            rows.add(new Row(member.partnerAlias(), "공유한 활동 없음"
                + (connected.isAfter(window.from()) ? " · " + connected + " 신청" : "")));
        });
        return result(question, window.label() + (lessonsRead
            ? " 공유한 완료 운동과 끝난 확정 PT(불참 기록 제외)가 모두 없는 회원은 " : " 공유한 완료 운동이 없는 회원은 ")
            + listed.size() + "명이에요." + SHARED_ONLY + " 운동을 하지 않았다는 뜻은 아니에요."
            + (unknown > 0 ? " 기록을 공유하지 않아 확인할 수 없는 회원 " + unknown + "명은 넣지 않았어요." : "")
            + capped(listed.size()), rows, sources);
    }

    // ---------------------------------------------------------------- 읽기. 연결 ID 는 모두 위에서 확인한 것이다.

    /** 시작 순. PT 기능이 꺼졌거나 읽지 못하면 null. */
    private List<Lesson> lessons(Question question, Set<String> linkIds, Window window) {
        // 테이블은 기능이 꺼져도 있으므로 같은 플래그로 켜지는 빈이 있을 때만 읽는다.
        if (calendar.getIfAvailable() == null) return null;
        return read(() -> ofLinkedMembers(question, linkIds, ids -> jdbc.query("SELECT appointment_id, link_id, member_id,"
                + " appointment_date, start_time, end_time, status FROM trainer_pt_appointments"
                + " WHERE link_id IN (:ids) AND trainer_id = :trainerId"
                + " AND appointment_date BETWEEN :from AND :to AND status IN ('PENDING', 'CONFIRMED')",
            range(window, ids).addValue("trainerId", question.trainerId()),
            (rs, row) -> {
                LocalDate date = rs.getObject("appointment_date", LocalDate.class);
                String linkId = rs.getString("link_id");
                return new Owned<>(linkId, rs.getString("member_id"), new Lesson(rs.getString("appointment_id"), linkId,
                    date.atTime(rs.getObject("start_time", LocalTime.class)),
                    date.atTime(rs.getObject("end_time", LocalTime.class)), "CONFIRMED".equals(rs.getString("status"))));
            })).stream().sorted((a, b) -> a.start().equals(b.start())
                ? a.id().compareTo(b.id()) : a.start().compareTo(b.start())).toList());
    }

    /**
     * 예약 ID 별 COMPLETED 나 NO_SHOW. 정정한 기록은 뺀다. 기록한 날이 아니라 수업이 끝난 날로 본다. 읽지 못하면 null.
     * V24 와 V25 는 콜레이션이 다를 수 있어 SQL 로 조인하지 않는다.
     */
    private Map<String, String> outcomes(Question question, Set<String> linkIds, Window window) {
        return read(() -> {
            Map<String, String> outcomes = new HashMap<>();
            ofLinkedMembers(question, linkIds, ids -> jdbc.query("SELECT e.link_id, e.member_id, e.appointment_id, e.kind"
                    + " FROM trainer_pt_session_events e"
                    + " WHERE e.link_id IN (:ids) AND e.trainer_id = :trainerId AND e.kind IN ('COMPLETED', 'NO_SHOW')"
                    + " AND e.lesson_ended_at >= :start AND e.lesson_ended_at < :end AND NOT EXISTS"
                    + " (SELECT 1 FROM trainer_pt_session_events r WHERE r.reverses_id = e.event_id)",
                new MapSqlParameterSource("ids", ids).addValue("trainerId", question.trainerId())
                    .addValue("start", utc(window.from())).addValue("end", utc(window.to().plusDays(1))),
                (rs, row) -> new Owned<>(rs.getString("link_id"), rs.getString("member_id"),
                    Map.entry(rs.getString("appointment_id"), rs.getString("kind")))))
                .forEach(outcome -> outcomes.put(outcome.getKey(), outcome.getValue()));
            return outcomes;
        });
    }

    /** 끝난 확정 수업이 있는 연결. 불참으로 기록한 수업만 뺀다. PT 기능이 꺼져 있으면 비어 있고, 읽지 못하면 null. */
    private Set<String> attended(Question question, Set<String> linkIds, Window window) {
        if (calendar.getIfAvailable() == null) return Set.of();
        List<Lesson> lessons = lessons(question, linkIds, window);
        Map<String, String> outcomes = lessons == null ? null
            : sessions.getIfAvailable() == null ? Map.of() : outcomes(question, linkIds, window);
        if (outcomes == null) return null;
        return lessons.stream()
            .filter(lesson -> lesson.finished(question.now()) && !"NO_SHOW".equals(outcomes.get(lesson.id())))
            .map(Lesson::linkId).collect(Collectors.toSet());
    }

    /**
     * 지금 유효한 공유만 읽는다. 공유 기능이 꺼졌거나 읽지 못하면 null.
     *
     * <p>TrainerShareService 는 회원마다 여러 번 읽고 끝난 공유를 정리하며 쓰기도 해서, 같은 조건을 모아 읽기만 한다. 원본 해시는
     * 비교하지 않는다. 운동 기록은 수정할 수 없고, 삭제하면 같은 트랜잭션에서 공유가 끝난다. 내보내는 것도 날짜뿐이다.
     * <br>해시에는 카탈로그의 운동 이름도 들어간다. 관리자가 이름을 바꾸면 공유 화면에서는 그 공유가 끝나지만, 누가 조회하거나
     * 정리 작업이 닫을 때까지 여기서는 그 날짜를 센다.
     * <br>V1·V16·V17 은 콜레이션이 다를 수 있어 SQL 로 조인하지 않는다.
     */
    private Shared shared(Question question, Set<String> linkIds, Window window) {
        if (!sharingEnabled) return null;
        return read(() -> {
            Map<String, ShareConsent> consents = shareConsents(question, linkIds);
            record Share(String shareId, String consentId, String sessionId) {
            }
            List<Share> shares = chunked(consents.keySet(), ids -> jdbc.query("SELECT share_id, consent_id, item_id"
                    + " FROM trainer_shares WHERE consent_id IN (:ids) AND item_type = 'WORKOUT' AND ended_at IS NULL"
                    + " AND expires_at > :now",
                new MapSqlParameterSource("ids", ids)
                    .addValue("now", LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)),
                (rs, row) -> new Share(rs.getString("share_id"), rs.getString("consent_id"), rs.getString("item_id"))));
            record Workout(String sessionId, String memberId, LocalDate date) {
            }
            // 유효 세트가 하나 이상 있어야 완료한 운동이다. 회원 본인의 출석 집계와 같은 기준이다.
            Map<String, Workout> workouts = chunked(shares.stream().map(Share::sessionId).collect(Collectors.toSet()),
                ids -> jdbc.query("SELECT s.workout_session_id, s.user_id, s.workout_date FROM workout_sessions s"
                        + " WHERE s.workout_session_id IN (:ids) AND s.workout_date BETWEEN :from AND :to"
                        + " AND EXISTS (SELECT 1 FROM workout_sets ws WHERE ws.workout_session_id = s.workout_session_id"
                        + " AND ws.set_index >= 1 AND ws.reps > 0)", range(window, ids),
                    (rs, row) -> new Workout(rs.getString("workout_session_id"), rs.getString("user_id"),
                        rs.getObject("workout_date", LocalDate.class))))
                .stream().collect(Collectors.toMap(Workout::sessionId, Function.identity()));

            Set<SharedWorkout> found = new HashSet<>();
            for (Share share : shares) {
                ShareConsent granted = consents.get(share.consentId());
                Workout workout = workouts.get(share.sessionId());
                if (workout != null && workout.memberId().equals(granted.memberId())) {
                    found.add(new SharedWorkout(granted.linkId(), share.shareId(), workout.date()));
                }
            }
            return new Shared(consents.values().stream().map(ShareConsent::linkId).collect(Collectors.toSet()), found);
        });
    }

    private record ShareConsent(String consentId, String linkId, String memberId, long memberEpoch, long sensitiveEpoch) {
    }

    /**
     * 이 트레이너에게 제공하는 동의 가운데 민감정보 동의가 그때부터 끊기지 않은 것. 철회한 뒤 다시 동의했으면 세대가 다르다.
     * 회원의 epoch 가 바뀌었다면 연결부터 끝났으므로 동의끼리만 비교해도 된다.
     */
    private Map<String, ShareConsent> shareConsents(Question question, Set<String> linkIds) {
        List<ShareConsent> granted = ofLinkedMembers(question, linkIds, ids -> jdbc.query("SELECT consent_id, link_id,"
                + " member_id, member_epoch, sensitive_epoch FROM trainer_share_consents"
                + " WHERE active_link_id IN (:ids) AND ended_at IS NULL AND trainer_id = :trainerId"
                + " AND trainer_epoch = :trainerEpoch AND notice_version = :notice",
            new MapSqlParameterSource("ids", ids).addValue("trainerId", question.trainerId())
                .addValue("trainerEpoch", question.trainerEpoch()).addValue("notice", SHARE_NOTICE),
            (rs, row) -> new Owned<>(rs.getString("link_id"), rs.getString("member_id"),
                new ShareConsent(rs.getString("consent_id"), rs.getString("link_id"), rs.getString("member_id"),
                    rs.getLong("member_epoch"), rs.getLong("sensitive_epoch")))));
        record Sensitive(String memberId, long memberEpoch, long generation) {
        }
        Set<Sensitive> current = new HashSet<>(chunked(
            granted.stream().map(ShareConsent::memberId).collect(Collectors.toSet()),
            ids -> jdbc.query("SELECT user_id, access_epoch, generation FROM trainer_privacy_consents"
                    + " WHERE user_id IN (:ids) AND purpose = 'SENSITIVE' AND granted = 1 AND notice_version = :version",
                new MapSqlParameterSource("ids", ids).addValue("version", ConsentPurpose.SENSITIVE.version()),
                (rs, row) -> new Sensitive(rs.getString("user_id"), rs.getLong("access_epoch"), rs.getLong("generation")))));
        return granted.stream()
            .filter(item -> current.contains(new Sensitive(item.memberId(), item.memberEpoch(), item.sensitiveEpoch())))
            .collect(Collectors.toMap(ShareConsent::consentId, Function.identity()));
    }

    /**
     * 읽지 못하면 null. 원인 메시지에는 식별자나 기록이 섞일 수 있어 남기지 않는다. 거절은 "확인할 수 없음"으로 바꾸지 않고
     * 이유 없는 404 로 낸다.
     */
    private static <T> T read(Supplier<T> query) {
        try {
            return query.get();
        } catch (BusinessException | AccountAccessException e) {
            throw notFound();
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().is4xxClientError()) throw notFound();
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 연결 ID 로 찾은 행에서 꺼낸 값과, 그 행에 적힌 회원. */
    private record Owned<T>(String linkId, String memberId, T value) {
    }

    /**
     * 연결의 회원과 행에 적힌 회원이 같은 것만. 두 값이 같다는 것은 DB 제약이 지켜 주지 않는다. 어긋난 행을 세면 남의 기록이나
     * 샌드박스 경계 밖의 기록이 명단과 합계에 섞인다. 콜레이션이 다를 수 있어 SQL 로 조인하지 않는다.
     */
    private <T> List<T> ofLinkedMembers(Question question, Set<String> linkIds,
                                        Function<List<String>, List<Owned<T>>> query) {
        Map<String, String> members = chunked(linkIds, ids -> jdbc.query("SELECT link_id, member_id FROM trainer_links"
                + " WHERE link_id IN (:ids) AND trainer_id = :trainerId",
            new MapSqlParameterSource("ids", ids).addValue("trainerId", question.trainerId()),
            (rs, row) -> Map.entry(rs.getString("link_id"), rs.getString("member_id"))))
            .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return chunked(linkIds, query).stream()
            .filter(row -> row.memberId().equals(members.get(row.linkId()))).map(Owned::value).toList();
    }

    /** 비어 있으면 읽지 않는다. 회원이 아주 많을 때만 나눠 읽는다. */
    private static <T> List<T> chunked(Collection<String> ids, Function<List<String>, List<T>> query) {
        List<String> all = List.copyOf(ids);
        List<T> rows = new ArrayList<>();
        for (int from = 0; from < all.size(); from += CHUNK) {
            rows.addAll(query.apply(all.subList(from, Math.min(from + CHUNK, all.size()))));
        }
        return rows;
    }

    private static MapSqlParameterSource range(Window window, List<String> ids) {
        return new MapSqlParameterSource("ids", ids).addValue("from", window.from()).addValue("to", window.to());
    }

    private static LocalDateTime utc(LocalDate kstDate) {
        return LocalDateTime.ofInstant(kstDate.atStartOfDay(KST).toInstant(), ZoneOffset.UTC);
    }

    // ---------------------------------------------------------------- 답

    private static CoachToolResult result(Question question, String text, List<Row> rows, Source... sources) {
        return new CoachToolResult(text, List.of(sources), List.copyOf(rows), question.topic().suggestions);
    }

    private static CoachToolResult unavailable(Question question, String text, Source... sources) {
        return result(question, text, List.of(), sources);
    }

    private static CoachToolResult notYet(Question question) {
        return result(question, question.window().label() + "는 아직 시작하지 않아 셀 기록이 없어요."
            + " 이번 주나 이번 달처럼 지난 날이 있는 기간으로 물어봐 주세요.", List.of(question.window().row()));
    }

    private static CoachToolResult noMembers(Question question) {
        return result(question, "지금 연결된 회원이 없어요.", List.of(), MEMBERS);
    }

    private static String capped(int total) {
        return total > MAX_ROWS ? " 목록에는 " + MAX_ROWS + "개만 보여드려요." : "";
    }

    /** 받은 값은 오류에 넣지 않는다. 자유 입력이 응답이나 로그에 남지 않게 한다. */
    private static <E extends Enum<E>> E named(E[] values, String name) {
        return Arrays.stream(values).filter(value -> value.name().equals(name)).findFirst()
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INPUT_VALUE));
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }
}
