package com.fitcore.api.domain.trainer.inquiry;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Source;
import com.fitcore.api.domain.trainer.membership.Membership;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.trainer.share.ShareContract.Exercise;
import com.fitcore.api.domain.trainer.share.ShareContract.ExerciseSet;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 회원 명단을 서로 견주는 두 질문에 답한다. PT 출석률이 가장 낮은 회원과, 공유한 근력 운동의 무게가 멈춘 회원이다. 읽기만
 * 하고, 질문·답·식별자를 저장하거나 로그로 남기지 않는다.
 *
 * <p>로그인, 역할, 샌드박스, 연결, 동의를 읽기 전과 답하기 직전에 모두 확인한다. 읽는 사이 끝난 연결과 공유는 답에서 빠진다.
 * <br>트랜잭션을 열지 않는다. MariaDB 의 REPEATABLE READ 로 묶이면 뒤의 확인이 방금 커밋된 철회를 보지 못한다.
 *
 * <p>회원마다 따로 읽지 않고 연결 ID 로 모아 읽는다. 비교하지 못한 회원은 누구인지 밝히지 않고 수만 알리며, 모르는 값을 0 으로
 * 바꾸지 않는다.
 */
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
class CoachRankingTools {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int CHUNK = 500;

    // 정체는 CoachHealthTools 의 한 회원 답과 같은 기준으로 판단한다. 두 답이 같은지는 테스트가 확인한다.
    private static final Set<String> WORK_SETS = Set.of("working", "failure");
    private static final BigDecimal MAX_WEIGHT_KG = BigDecimal.valueOf(500);
    private static final int MAX_REPS = 50;
    private static final int MIN_DAYS = 5;
    private static final double MIN_CHANGE = 0.025;
    private static final int PLATEAU_SPAN = 21;
    private static final int PLATEAU_SESSIONS = 3;

    /** ShareItems 가 내보내는 값. 승인한 내용과 같은지 비교하려면 똑같이 만들어야 한다. */
    private static final Set<String> SHARED_SET_TYPES =
        Set.of("working", "warmup", "drop", "failure", "timed", "distance", "interval");
    private static final String CUSTOM_EXERCISE = "직접 입력한 운동";
    private static final ObjectMapper CANONICAL = JsonMapper.builder().build();

    private static final Source LESSONS = new Source("PT 수업 관리의 등록·수업 기록", "/pt-calendar");
    private static final Source SHARES = new Source("회원이 공유한 운동 기록", "/trainer/shares");
    private static final Source MEMBERS = new Source("지금 연결된 회원 목록", "/trainer/members");

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final MembershipService memberships;
    private final ObjectProvider<PtAppointmentService> calendar;
    private final ObjectProvider<PtSessionService> sessions;
    private final NamedParameterJdbcTemplate jdbc;
    private final boolean sharingEnabled;

    private Clock clock = Clock.system(KST);

    CoachRankingTools(SecurityUtils securityUtils, TrainerAccess access, MembershipService memberships,
                      ObjectProvider<PtAppointmentService> calendar, ObjectProvider<PtSessionService> sessions,
                      NamedParameterJdbcTemplate jdbc,
                      @Value("${fit.trainer.sharing-enabled:false}") boolean sharingEnabled) {
        this.securityUtils = securityUtils;
        this.access = access;
        this.memberships = memberships;
        this.calendar = calendar;
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.sharingEnabled = sharingEnabled;
    }

    private enum Topic {
        LOW_ATTENDANCE("이번 달 PT 출석 알려줘", "다음 주 PT가 안 잡힌 회원 알려줘"),
        ROSTER_PLATEAU("최근 3개월 벤치 정체 여부", "최근 14일 활동이 없는 회원 알려줘");

        private final List<String> suggestions;

        Topic(String... suggestions) {
            this.suggestions = List.of(suggestions);
        }
    }

    private enum Period {
        TODAY("오늘"), THIS_WEEK("이번 주"), THIS_MONTH("이번 달"), LAST_MONTH("지난달"), LAST_14_DAYS("최근 14일"),
        LAST_3_MONTHS("최근 3개월");

        private final String label;

        Period(String label) {
            this.label = label;
        }

        /** CoachRosterTools 와 같은 기간이다. 둘 다 이미 일어난 일만 세므로 오늘까지만 본다. */
        Window window(LocalDate today) {
            LocalDate first = today.withDayOfMonth(1);
            return switch (this) {
                case TODAY -> new Window(label, today, today);
                case THIS_WEEK -> new Window(label, today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), today);
                case THIS_MONTH -> new Window(label, first, today);
                case LAST_MONTH -> new Window(label, first.minusMonths(1), first.minusDays(1));
                case LAST_14_DAYS -> new Window(label, today.minusDays(13), today);
                case LAST_3_MONTHS -> new Window(label, today.minusMonths(3).plusDays(1), today);
            };
        }
    }

    /** KST 날짜이고 from 과 to 를 모두 포함한다. */
    private record Window(String label, LocalDate from, LocalDate to) {
        Row row() {
            return new Row("기간", from + " ~ " + to);
        }
    }

    /** 한 번의 질문. now 는 KST 이고, 자정을 넘기며 읽어도 날짜가 섞이지 않게 한 번만 읽는다. */
    private record Question(String trainerId, long trainerEpoch, Topic topic, Window window, LocalDateTime now) {
    }

    /**
     * @param trainerId 로그인한 트레이너 본인이어야 한다.
     * @throws BusinessException 모르는 주제·기간이면 400, 물을 수 없는 사람이면 403, 읽는 사이 권한이 바뀌었으면 404
     */
    public CoachToolResult answer(String trainerId, String topic, String period) {
        Topic asked = named(Topic.values(), topic);
        Period range = named(Period.values(), period);
        long epoch = enter(trainerId);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), KST);
        Question question = new Question(trainerId, epoch, asked, range.window(now.toLocalDate()), now);
        CoachToolResult result = switch (asked) {
            case LOW_ATTENDANCE -> lowAttendance(question);
            case ROSTER_PLATEAU -> rosterPlateau(question);
        };
        if (epoch != enter(trainerId)) throw notFound();
        return result;
    }

    // ---------------------------------------------------------------- 권한

    /** 지금 물을 수 있는 트레이너의 권한 세대. */
    private long enter(String trainerId) {
        if (trainerId == null || !trainerId.equals(currentUserId()) || JwtFilter.DEMO_USER_ID.equals(trainerId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long epoch = access.epoch(trainerId);
        access.requireTrainer(trainerId);
        if (access.outsideOwnSandbox(trainerId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        return epoch;
    }

    private String currentUserId() {
        try {
            return securityUtils.getCurrentUserId();
        } catch (IllegalStateException e) {
            return null; // 로그인 정보가 없는 스레드
        }
    }

    /** 양쪽 역할과 epoch, 샌드박스, 승인, 열린 연결, 서비스 동의가 모두 유효한 회원만. 한 번에 확인한다 (MembershipService). */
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

    // ---------------------------------------------------------------- 출석률

    /** 완료나 불참으로 기록한 수업만 분모다. 결과를 기록하지 않은 끝난 확정 수업은 따로 센다. */
    private record Tally(int completed, int absent, int unrecorded) {
        static final Tally NONE = new Tally(0, 0, 0);
        /** 나눈 값이나 반올림한 값이 아니라 분수 그대로 비교한다. 기록이 있는 것끼리만 쓴다. */
        static final Comparator<Tally> BY_RATE =
            (a, b) -> Long.compare((long) a.completed * b.recorded(), (long) b.completed * a.recorded());

        int recorded() {
            return completed + absent;
        }

        String percent() {
            return Math.round(100.0 * completed / recorded()) + "%";
        }

        Row row(String alias) {
            return new Row(alias, "출석률 " + percent() + " · 완료 " + completed + "회 / 기록 " + recorded() + "회"
                + (unrecorded > 0 ? " · 결과 미기록 " + unrecorded + "회" : ""));
        }
    }

    private CoachToolResult lowAttendance(Question question) {
        List<Membership> before = roster();
        Map<String, Tally> tallies = tallies(question, linkIds(before));
        if (tallies == null) {
            return result(question, "PT 출석을 확인할 수 없어요. PT 캘린더에서 직접 확인해 주세요.", List.of(), LESSONS);
        }
        List<Membership> members = stillConnected(before);
        if (members.isEmpty()) return noMembers(question);
        Function<Membership, Tally> tally = member -> tallies.getOrDefault(member.linkId(), Tally.NONE);
        List<Membership> compared = members.stream().filter(member -> tally.apply(member).recorded() > 0).toList();
        int unrecorded = members.stream().mapToInt(member -> tally.apply(member).unrecorded()).sum();
        int missing = members.size() - compared.size();

        String label = question.window().label();
        List<Row> rows = new ArrayList<>(List.of(question.window().row()));
        List<Membership> lowest = List.of();
        String text;
        if (compared.isEmpty()) {
            text = label + " 완료나 불참으로 기록한 PT 수업이 없어 출석률을 비교할 수 없어요. 출석률이 0%라는 뜻은 아니에요.";
        } else {
            Tally least = compared.stream().map(tally).min(Tally.BY_RATE).orElseThrow();
            lowest = compared.stream().filter(member -> Tally.BY_RATE.compare(tally.apply(member), least) == 0).toList();
            if (compared.size() == 1) {
                text = label + " 출석을 기록한 회원이 1명뿐이라 다른 회원과 비교하지 못했어요. 이 회원의 출석률은 " + least.percent()
                    + "예요.";
            } else if (lowest.size() == compared.size()) {
                text = label + " 출석을 기록한 회원 " + compared.size() + "명의 PT 출석률이 모두 " + least.percent() + "로 같아요.";
            } else {
                text = label + " PT 출석률이 가장 낮은 회원은 " + least.percent() + "인 " + lowest.size() + "명이에요.";
            }
            text += " 완료와 불참으로 기록한 수업만 계산했어요.";
        }
        lowest.stream().limit(CoachRosterTools.MAX_ROWS)
            .forEach(member -> rows.add(tally.apply(member).row(member.partnerAlias())));
        rows.add(new Row("비교한 회원", compared.size() + "명 / 연결된 회원 " + members.size() + "명"));
        if (missing > 0) {
            rows.add(new Row("출석 기록이 없어 뺀 회원", missing + "명"));
            if (!compared.isEmpty()) text += " 기록이 없는 회원 " + missing + "명은 비교하지 않았어요.";
        }
        if (unrecorded > 0) {
            rows.add(new Row("결과 미기록 수업", unrecorded + "회"));
            text += " 결과를 기록하지 않은 수업이 " + unrecorded + "회 있어, 기록하면 결과가 달라질 수 있어요.";
        }
        return result(question, text + capped(lowest.size()), rows, LESSONS, MEMBERS);
    }

    /**
     * 연결별 출석. CoachRosterTools 의 출석 답과 같은 기준이다. 정정한 기록은 빼고, 기록한 날이 아니라 수업이 끝난 KST 날짜로
     * 본다. 테이블은 기능이 꺼져도 있으므로 같은 플래그로 켜지는 빈이 있을 때만 읽는다. 읽지 못하면 null.
     * <br>V24 와 V25 는 콜레이션이 다를 수 있어 SQL 로 조인하지 않는다.
     */
    private Map<String, Tally> tallies(Question question, Set<String> linkIds) {
        if (calendar.getIfAvailable() == null || sessions.getIfAvailable() == null) return null;
        record Outcome(String linkId, String lessonId, boolean completed) {
        }
        record Lesson(String linkId, String id, LocalDateTime end) {
        }
        Window window = question.window();
        return read(() -> {
            Map<String, String> members = memberIds(question, linkIds);
            Map<String, Map<String, Boolean>> outcomes = new HashMap<>();
            owned(members, chunked(linkIds, ids -> jdbc.query("SELECT e.link_id, e.member_id, e.appointment_id, e.kind"
                    + " FROM trainer_pt_session_events e"
                    + " WHERE e.link_id IN (:ids) AND e.trainer_id = :trainerId AND e.kind IN ('COMPLETED', 'NO_SHOW')"
                    + " AND e.lesson_ended_at >= :start AND e.lesson_ended_at < :end AND NOT EXISTS"
                    + " (SELECT 1 FROM trainer_pt_session_events r WHERE r.reverses_id = e.event_id)",
                ids(question, ids).addValue("start", utc(window.from())).addValue("end", utc(window.to().plusDays(1))),
                (rs, row) -> new Owned<>(rs.getString("link_id"), rs.getString("member_id"), new Outcome(
                    rs.getString("link_id"), rs.getString("appointment_id"), "COMPLETED".equals(rs.getString("kind")))))))
                .forEach(outcome -> outcomes.computeIfAbsent(outcome.linkId(), link -> new HashMap<>())
                    .put(outcome.lessonId(), outcome.completed()));
            Map<String, Integer> unrecorded = new HashMap<>();
            owned(members, chunked(linkIds, ids -> jdbc.query("SELECT appointment_id, link_id, member_id, appointment_date,"
                    + " end_time FROM trainer_pt_appointments WHERE link_id IN (:ids) AND trainer_id = :trainerId"
                    + " AND appointment_date BETWEEN :from AND :to AND status = 'CONFIRMED'",
                ids(question, ids).addValue("from", window.from()).addValue("to", window.to()),
                (rs, row) -> new Owned<>(rs.getString("link_id"), rs.getString("member_id"), new Lesson(
                    rs.getString("link_id"), rs.getString("appointment_id"),
                    rs.getObject("appointment_date", LocalDate.class).atTime(rs.getObject("end_time", LocalTime.class)))))))
                .stream().filter(lesson -> !lesson.end().isAfter(question.now())
                    && !outcomes.getOrDefault(lesson.linkId(), Map.of()).containsKey(lesson.id()))
                .forEach(lesson -> unrecorded.merge(lesson.linkId(), 1, Integer::sum));

            Map<String, Tally> tallies = new HashMap<>();
            for (String linkId : linkIds) {
                Collection<Boolean> recorded = outcomes.getOrDefault(linkId, Map.of()).values();
                int completed = (int) recorded.stream().filter(Boolean::booleanValue).count();
                tallies.put(linkId, new Tally(completed, recorded.size() - completed, unrecorded.getOrDefault(linkId, 0)));
            }
            return tallies;
        });
    }

    // ---------------------------------------------------------------- 정체

    /** 하루의 최고 세트. 무게가 같으면 횟수가 많은 쪽이다. */
    private record Top(LocalDate date, BigDecimal weightKg, int reps) {
        static final BinaryOperator<Top> BEST =
            BinaryOperator.maxBy(Comparator.comparing(Top::weightKg).thenComparingInt(Top::reps));
    }

    /** 한 회원이 공유한 종목 하나. unknown 은 했지만 견줄 수 있는 무게가 없는 날이며 0kg 이 아니다. */
    private record Lift(String name, Map<LocalDate, Top> days, Set<LocalDate> unknown) {
        Lift(String name) {
            this(name, new TreeMap<>(), new HashSet<>());
        }
    }

    private enum Verdict { UNKNOWN, MOVING, PLATEAU }

    /** text 는 정체일 때만 있다. */
    private record Judged(Verdict verdict, String text) {
    }

    private CoachToolResult rosterPlateau(Question question) {
        Window window = question.window();
        // 이보다 짧은 기간은 무엇이 적혀 있어도 정체로 판단할 수 없으므로 건강 기록을 읽지 않는다.
        if (ChronoUnit.DAYS.between(window.from(), window.to()) < PLATEAU_SPAN) {
            return result(question, window.label() + "만으로는 정체인지 판단할 수 없어요. " + PLATEAU_SPAN
                + "일 이상에 걸친 기록이 필요해요. 최근 3개월로 다시 물어봐 주세요.", List.of(window.row()), SHARES);
        }
        List<Membership> before = roster();
        Shared first = shared(question, linkIds(before));
        Map<Share, Day> days = first == null ? null : days(question, first.shares());
        if (days == null) return unreadable(question);
        // 기록을 다 읽은 뒤에 연결, 동의, 공유를 다시 확인한다. 그 사이 끝난 공유는 이미 읽었어도 뺀다.
        List<Membership> members = stillConnected(before);
        Shared again = shared(question, linkIds(members));
        if (again == null) return unreadable(question);
        if (members.isEmpty()) return noMembers(question);
        Map<String, Map<String, Lift>> lifts = lifts(days, again.shares());

        List<Row> rows = new ArrayList<>(List.of(window.row()));
        int stalled = 0;
        int moving = 0;
        int insufficient = 0;
        int closed = 0;
        for (Membership member : members) {
            if (!first.links().contains(member.linkId()) || !again.links().contains(member.linkId())) {
                closed++;
                continue;
            }
            List<Judged> judged = lifts.getOrDefault(member.linkId(), Map.of()).values().stream()
                .map(CoachRankingTools::judge).toList();
            String stalls = judged.stream().filter(each -> each.verdict() == Verdict.PLATEAU).map(Judged::text)
                .collect(Collectors.joining(" / "));
            if (!stalls.isEmpty()) {
                if (stalled++ < CoachRosterTools.MAX_ROWS) rows.add(new Row(member.partnerAlias(), stalls));
            } else if (judged.stream().anyMatch(each -> each.verdict() == Verdict.MOVING)) {
                moving++;
            } else {
                insufficient++;
            }
        }
        int known = stalled + moving;
        rows.add(new Row("판단한 회원", known + "명 / 연결된 회원 " + members.size() + "명"));
        String text = known == 0
            ? window.label() + " 공유 기록으로 정체인지 판단할 수 있는 회원이 없어요. 정체한 회원이 없다는 뜻은 아니에요."
            : window.label() + " 공유한 바벨 종목 가운데 하나라도 기록상 정체로 볼 수 있는 회원은 " + stalled + "명이에요."
                + " 최고 기록 뒤 3주 이상, 세 번 이상 운동하고도 넘지 못했고 전체 흐름도 그대로일 때만 셌어요."
                + " 원인은 이 기록만으로 알 수 없어요.";
        text += " 회원이 공유한 기록만 봤고, 한 손 무게인지 어느 기구인지 알 수 없는 덤벨·머신·케이블·맨몸 종목은 비교하지 않았어요.";
        if (insufficient > 0) {
            rows.add(new Row("기록이 부족해 판단하지 않은 회원", insufficient + "명"));
            text += " 견줄 기록이 부족한 회원 " + insufficient + "명은 판단하지 않았어요.";
        }
        if (closed > 0) {
            rows.add(new Row("공유하지 않아 확인할 수 없는 회원", closed + "명"));
            text += " 기록을 공유하지 않아 확인할 수 없는 회원 " + closed + "명은 넣지 않았어요.";
        }
        return result(question, text + capped(stalled), rows, SHARES, MEMBERS);
    }

    /** 마지막 최고 기록 뒤 3주 이상, 세 번 이상 운동했는데도 넘기지 못했고 전체 흐름이 오르지도 내리지도 않을 때만 정체다. */
    private static Judged judge(Lift lift) {
        List<Top> tops = List.copyOf(lift.days().values());
        if (tops.size() < MIN_DAYS || span(tops.getFirst(), tops.getLast()) < PLATEAU_SPAN) {
            return new Judged(Verdict.UNKNOWN, null);
        }
        // 같은 기록이면 먼저 세운 날이다.
        Top best = tops.stream().reduce(Top.BEST).orElseThrow();
        long stale = span(best, tops.getLast());
        int after = tops.size() - 1 - tops.indexOf(best);
        if (stale < PLATEAU_SPAN) return new Judged(Verdict.MOVING, null);
        if (after < PLATEAU_SESSIONS) return new Judged(Verdict.UNKNOWN, null);
        if (direction(tops) != 0) return new Judged(Verdict.MOVING, null);
        long unknown = lift.unknown().stream().filter(date -> !lift.days().containsKey(date)).count();
        return new Judged(Verdict.PLATEAU, "%s 최고 %skg × %d회(%s) 뒤 %d일 동안 %d번 운동".formatted(lift.name(),
            best.weightKg().stripTrailingZeros().toPlainString(), best.reps(), best.date(), stale, after)
            + (unknown == 0 ? "" : ", 무게를 알 수 없는 %d일 제외".formatted(unknown)));
    }

    /** 두 날씩 비교한 기울기의 중앙값(Theil–Sen)으로 본 방향. 1 은 오름, -1 은 내림, 0 은 변화가 작음. */
    private static int direction(List<Top> tops) {
        double slope = median(IntStream.range(0, tops.size()).boxed()
            .flatMap(i -> IntStream.range(i + 1, tops.size()).mapToObj(j ->
                (tops.get(j).weightKg().doubleValue() - tops.get(i).weightKg().doubleValue())
                    / span(tops.get(i), tops.get(j))))
            .toList());
        double change = slope * span(tops.getFirst(), tops.getLast());
        double typical = median(tops.stream().map(top -> top.weightKg().doubleValue()).toList());
        return Math.abs(change) < typical * MIN_CHANGE ? 0 : (int) Math.signum(change);
    }

    private static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        int middle = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(middle) : (sorted.get(middle - 1) + sorted.get(middle)) / 2;
    }

    private static long span(Top from, Top to) {
        return ChronoUnit.DAYS.between(from.date(), to.date());
    }

    // ---------------------------------------------------------------- 공유한 운동

    /** hash 는 회원이 승인한 미리보기의 해시. */
    private record Share(String shareId, String consentId, String linkId, String memberId, String sessionId, String hash) {
    }

    /** links 는 지금 이 트레이너에게 기록을 제공하기로 한 회원의 연결이다. */
    private record Shared(Set<String> links, Set<Share> shares) {
    }

    private record ShareConsent(String consentId, String linkId, String memberId, long memberEpoch, long sensitiveEpoch) {
    }

    /**
     * 지금 유효한 운동 공유. 이 트레이너에게 제공하는 동의가 이 연결과 권한 세대, 고지 버전 그대로이고, 민감정보 동의도 그때부터
     * 끊기지 않은 것만이다. 공유 기능이 꺼졌거나 읽지 못하면 null.
     * <br>TrainerShareService 는 회원마다 여러 번 읽고 끝난 공유를 정리하며 쓰기도 해서, 같은 조건을 모아 읽기만 한다.
     */
    private Shared shared(Question question, Set<String> linkIds) {
        if (!sharingEnabled) return null;
        record Sensitive(String memberId, long memberEpoch, long generation) {
        }
        return read(() -> {
            List<ShareConsent> granted = owned(memberIds(question, linkIds), chunked(linkIds, ids -> jdbc.query(
                "SELECT consent_id, link_id, member_id, member_epoch, sensitive_epoch FROM trainer_share_consents"
                    + " WHERE active_link_id IN (:ids) AND ended_at IS NULL AND trainer_id = :trainerId"
                    + " AND trainer_epoch = :trainerEpoch AND notice_version = :notice",
                ids(question, ids).addValue("trainerEpoch", question.trainerEpoch())
                    .addValue("notice", CoachRosterTools.SHARE_NOTICE),
                (rs, row) -> new Owned<>(rs.getString("link_id"), rs.getString("member_id"),
                    new ShareConsent(rs.getString("consent_id"), rs.getString("link_id"), rs.getString("member_id"),
                        rs.getLong("member_epoch"), rs.getLong("sensitive_epoch"))))));
            Set<Sensitive> current = new HashSet<>(chunked(
                granted.stream().map(ShareConsent::memberId).collect(Collectors.toSet()),
                ids -> jdbc.query("SELECT user_id, access_epoch, generation FROM trainer_privacy_consents"
                        + " WHERE user_id IN (:ids) AND purpose = 'SENSITIVE' AND granted = 1 AND notice_version = :version",
                    ids(question, ids).addValue("version", ConsentPurpose.SENSITIVE.version()),
                    (rs, row) -> new Sensitive(rs.getString("user_id"), rs.getLong("access_epoch"),
                        rs.getLong("generation")))));
            Map<String, ShareConsent> consents = granted.stream()
                .filter(item -> current.contains(new Sensitive(item.memberId(), item.memberEpoch(), item.sensitiveEpoch())))
                .collect(Collectors.toMap(ShareConsent::consentId, Function.identity()));
            List<Share> shares = chunked(consents.keySet(), ids -> jdbc.query("SELECT share_id, consent_id, item_id,"
                    + " content_hash FROM trainer_shares WHERE consent_id IN (:ids) AND item_type = 'WORKOUT'"
                    + " AND ended_at IS NULL AND expires_at > :now",
                ids(question, ids).addValue("now", LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)),
                (rs, row) -> {
                    ShareConsent consent = consents.get(rs.getString("consent_id"));
                    return new Share(rs.getString("share_id"), consent.consentId(), consent.linkId(), consent.memberId(),
                        rs.getString("item_id"), rs.getString("content_hash"));
                }));
            return new Shared(consents.values().stream().map(ShareConsent::linkId).collect(Collectors.toSet()),
                Set.copyOf(shares));
        });
    }

    private record Workout(String memberId, LocalDate date, Integer minutes) {
    }

    /** 원본의 세트 한 줄. 운동 id 와 이름은 카탈로그 이름을 찾는 데만 쓰고 내보내지 않는다. */
    private record SetRow(String sessionId, Integer order, String exerciseId, String name, int index, String type,
                          String mode, BigDecimal weightKg, int reps, Integer restSec) {
        /** 준비, 드롭, 보조 세트는 최고 기록이 아니다. */
        boolean work() {
            return index >= 1 && WORK_SETS.contains(key(type));
        }

        /** 비어 있거나 0 인 무게는 0kg 을 들었다는 뜻이 아니고, 횟수가 아닌 방식으로 적은 세트는 견줄 수 없다. */
        boolean measured() {
            return "weightreps".equals(key(mode)) && weightKg != null && weightKg.signum() > 0
                && weightKg.compareTo(MAX_WEIGHT_KG) <= 0 && reps > 0 && reps <= MAX_REPS;
        }
    }

    /** 공유한 운동 하나의 날짜와, 그날 한 것 가운데 견줄 수 있는 종목. */
    private record Day(LocalDate date, List<Performed> lifts) {
    }

    /** 이 기간의 공유한 운동. 회원의 것이 아니거나 승인한 내용과 달라진 운동은 쓰지 않는다. 읽지 못하면 null. */
    private Map<Share, Day> days(Question question, Set<Share> shares) {
        return read(() -> {
            Map<String, Workout> workouts = new HashMap<>();
            chunked(shares.stream().map(Share::sessionId).collect(Collectors.toSet()), ids -> jdbc.query(
                "SELECT workout_session_id, user_id, workout_date, duration_min FROM workout_sessions"
                    + " WHERE workout_session_id IN (:ids) AND workout_date BETWEEN :from AND :to",
                ids(question, ids).addValue("from", question.window().from()).addValue("to", question.window().to()),
                (rs, row) -> Map.entry(rs.getString("workout_session_id"), new Workout(rs.getString("user_id"),
                    rs.getObject("workout_date", LocalDate.class), rs.getObject("duration_min", Integer.class)))))
                .forEach(workout -> workouts.put(workout.getKey(), workout.getValue()));
            Set<Share> own = shares.stream().filter(share -> workouts.containsKey(share.sessionId())
                && share.memberId().equals(workouts.get(share.sessionId()).memberId())).collect(Collectors.toSet());
            Map<String, List<SetRow>> sets = chunked(own.stream().map(Share::sessionId).collect(Collectors.toSet()),
                ids -> jdbc.query("SELECT workout_session_id, exercise_order, exercise_id, exercise_name_snapshot, set_index,"
                        + " set_type, tracking_mode, weight_kg, reps, rest_sec FROM workout_sets"
                        + " WHERE workout_session_id IN (:ids)"
                        + " ORDER BY workout_session_id, exercise_order, set_index, workout_set_id", ids(question, ids),
                    (rs, row) -> new SetRow(rs.getString("workout_session_id"), rs.getObject("exercise_order", Integer.class),
                        rs.getString("exercise_id"), rs.getString("exercise_name_snapshot"), rs.getInt("set_index"),
                        rs.getString("set_type"), rs.getString("tracking_mode"), plain(rs.getBigDecimal("weight_kg")),
                        rs.getInt("reps"), rs.getObject("rest_sec", Integer.class))))
                .stream().collect(Collectors.groupingBy(SetRow::sessionId));
            Catalog catalog = own.isEmpty() ? new Catalog(List.of()) : catalog();

            Map<Share, Day> days = new HashMap<>();
            for (Share share : own) {
                Workout workout = workouts.get(share.sessionId());
                List<Performed> performed = performed(sets.getOrDefault(share.sessionId(), List.of()), catalog);
                if (!share.hash().equals(hash(share, workout, performed))) continue;
                days.put(share, new Day(workout.date(),
                    performed.stream().filter(exercise -> catalog.comparable(exercise.name())).toList()));
            }
            return days;
        });
    }

    /** 지금도 열려 있는 공유만 연결과 종목별로 모은다. DB 를 읽지 않는다. */
    private static Map<String, Map<String, Lift>> lifts(Map<Share, Day> days, Set<Share> open) {
        Map<String, Map<String, Lift>> lifts = new HashMap<>();
        days.forEach((share, day) -> {
            if (!open.contains(share)) return;
            Map<String, Lift> member = lifts.computeIfAbsent(share.linkId(), link -> new TreeMap<>());
            day.lifts().forEach(exercise -> exercise.sets().stream().filter(SetRow::work).forEach(set -> {
                Lift lift = member.computeIfAbsent(key(exercise.name()), name -> new Lift(exercise.name()));
                if (set.measured()) {
                    lift.days().merge(day.date(), new Top(day.date(), set.weightKg(), set.reps()), Top.BEST);
                } else {
                    lift.unknown().add(day.date());
                }
            }));
        });
        return lifts;
    }

    /** 공유 화면에 보이는 운동 하나. name 은 카탈로그의 이름이거나 CUSTOM_EXERCISE 다. */
    private record Performed(String name, List<SetRow> sets) {
    }

    private static List<Performed> performed(List<SetRow> sets, Catalog catalog) {
        record Exercised(Integer order, String exerciseId, String name) {
        }
        Map<Exercised, List<SetRow>> grouped = new LinkedHashMap<>();
        sets.forEach(set -> grouped.computeIfAbsent(new Exercised(set.order(), set.exerciseId(), set.name()),
            exercise -> new ArrayList<>()).add(set));
        return grouped.entrySet().stream().map(each -> new Performed(
            catalog.name(each.getKey().exerciseId(), each.getKey().name()), each.getValue())).toList();
    }

    /** ShareItems.Approved 와 같은 모양이다. 어긋나면 그 공유를 쓰지 않으므로 틀려도 더 보여 주지는 않는다. */
    record Approved(String notice, String linkId, String itemType, String itemId, ShareContent content) {
    }

    /**
     * 지금 원본의 해시. 무게가 답에 나가므로 공유 화면과 똑같이 회원이 승인한 미리보기와 비교한다. 원본이나 카탈로그 이름이 바뀐
     * 공유는 공유 화면에서도 끝난다.
     */
    private static String hash(Share share, Workout workout, List<Performed> performed) {
        List<Exercise> exercises = performed.stream().map(exercise -> new Exercise(exercise.name(),
            IntStream.range(0, exercise.sets().size()).mapToObj(i -> {
                SetRow set = exercise.sets().get(i);
                boolean known = set.type() != null && SHARED_SET_TYPES.contains(set.type());
                return new ExerciseSet(i + 1, known ? set.type() : "working", set.reps(), set.weightKg(), set.restSec());
            }).toList())).toList();
        try {
            byte[] json = CANONICAL.writeValueAsBytes(new Approved(CoachRosterTools.SHARE_NOTICE, share.linkId(),
                ShareItemType.WORKOUT.name(), share.sessionId(),
                new ShareContent(workout.date().toString(), workout.minutes(), exercises, null)));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            // 원인 메시지에는 기록 내용이 섞일 수 있어 붙이지 않는다.
            throw new IllegalStateException("share hash failed");
        }
    }

    // ---------------------------------------------------------------- 카탈로그

    private record CatalogRow(Long id, String nameKr, String nameEn, String equipment, String movement) {
        String displayName() {
            return Stream.of(nameKr, nameEn).filter(name -> name != null && !name.isBlank()).map(String::strip).findFirst()
                .orElse(null);
        }

        boolean named(String name) {
            return Stream.of(nameKr, nameEn).anyMatch(each -> each != null && name.equalsIgnoreCase(each.strip()));
        }

        /**
         * 바벨로만 하는 근력 운동. 적힌 kg 이 언제나 전체 무게다. 운동 기록에는 한 손 무게인지, 어느 기구인지, 몸무게에 더한 무게인지가
         * 없어, 다른 기구로도 할 수 있는 종목은 같은 kg 이라도 견줄 수 없다.
         */
        boolean barbellOnly() {
            return "barbell".equals(key(equipment)) && Set.of("compound", "isolation").contains(key(movement));
        }
    }

    /** 이름을 찾는 순서는 ShareItems 와 같다. 이름이 같은 행은 한 종목이고, 그 행이 모두 바벨 종목일 때만 견준다. */
    private static final class Catalog {
        private final List<CatalogRow> rows;
        private final Map<Long, String> names = new HashMap<>();
        private final Map<String, Boolean> comparable = new HashMap<>();

        Catalog(List<CatalogRow> rows) {
            this.rows = rows;
            for (CatalogRow row : rows) {
                String name = row.displayName();
                if (name == null) continue;
                names.put(row.id(), name);
                comparable.merge(key(name), row.barbellOnly(), Boolean::logicalAnd);
            }
        }

        String name(String exerciseId, String snapshot) {
            boolean numbered = exerciseId != null && exerciseId.matches("[0-9]{1,18}");
            String name = numbered ? names.get(Long.valueOf(exerciseId)) : null;
            if (name != null) return name;
            if (snapshot == null || snapshot.isBlank()) return CUSTOM_EXERCISE;
            return rows.stream().filter(row -> row.named(snapshot.strip()) && row.displayName() != null)
                .map(CatalogRow::displayName).findFirst().orElse(CUSTOM_EXERCISE);
        }

        boolean comparable(String name) {
            return comparable.getOrDefault(key(name), false);
        }
    }

    private Catalog catalog() {
        return new Catalog(jdbc.query("SELECT id, name_kr, name_en, equipment_req, movement_type FROM exercise_tier ORDER BY id",
            (rs, row) -> new CatalogRow(rs.getLong("id"), rs.getString("name_kr"), rs.getString("name_en"),
                rs.getString("equipment_req"), rs.getString("movement_type"))));
    }

    private static String key(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    /** 70.00 과 70 이 같은 해시가 되도록 ShareItems 와 똑같이 맞춘다. */
    private static BigDecimal plain(BigDecimal value) {
        if (value == null) return null;
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    // ---------------------------------------------------------------- 읽기. 연결 ID 는 모두 위에서 확인한 것이다.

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

    /** 연결의 실제 회원. 아래 owned 로 행의 주인을 맞춰 보는 데만 쓴다. */
    private Map<String, String> memberIds(Question question, Set<String> linkIds) {
        return chunked(linkIds, ids -> jdbc.query("SELECT link_id, member_id FROM trainer_links"
                + " WHERE link_id IN (:ids) AND trainer_id = :trainerId", ids(question, ids),
            (rs, row) -> Map.entry(rs.getString("link_id"), rs.getString("member_id"))))
            .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** 연결 ID 로 찾은 행에서 꺼낸 값과, 그 행에 적힌 회원. */
    private record Owned<T>(String linkId, String memberId, T value) {
    }

    /**
     * 연결의 회원과 행에 적힌 회원이 같은 것만. 두 값이 같다는 것은 DB 제약이 지켜 주지 않는다. 어긋난 행을 세면 남의 기록이나
     * 샌드박스 경계 밖의 기록이 섞인다. 콜레이션이 다를 수 있어 SQL 로 조인하지 않는다.
     */
    private static <T> List<T> owned(Map<String, String> members, List<Owned<T>> rows) {
        return rows.stream().filter(row -> row.memberId().equals(members.get(row.linkId()))).map(Owned::value).toList();
    }

    /** 비어 있으면 읽지 않는다. 아주 많을 때만 나눠 읽는다. */
    private static <T> List<T> chunked(Collection<String> ids, Function<List<String>, List<T>> query) {
        List<String> all = List.copyOf(ids);
        List<T> rows = new ArrayList<>();
        for (int from = 0; from < all.size(); from += CHUNK) {
            rows.addAll(query.apply(all.subList(from, Math.min(from + CHUNK, all.size()))));
        }
        return rows;
    }

    private static MapSqlParameterSource ids(Question question, List<String> ids) {
        return new MapSqlParameterSource("ids", ids).addValue("trainerId", question.trainerId());
    }

    private static LocalDateTime utc(LocalDate kstDate) {
        return LocalDateTime.ofInstant(kstDate.atStartOfDay(KST).toInstant(), ZoneOffset.UTC);
    }

    // ---------------------------------------------------------------- 답

    private static CoachToolResult result(Question question, String text, List<Row> rows, Source... sources) {
        return new CoachToolResult(text, List.of(sources), List.copyOf(rows), question.topic().suggestions);
    }

    private static CoachToolResult unreadable(Question question) {
        return result(question, "지금은 공유 기록을 확인할 수 없어 판단하지 않았어요.", List.of(), SHARES);
    }

    private static CoachToolResult noMembers(Question question) {
        return result(question, "지금 연결된 회원이 없어요.", List.of(), MEMBERS);
    }

    private static String capped(int total) {
        return total > CoachRosterTools.MAX_ROWS ? " 목록에는 " + CoachRosterTools.MAX_ROWS + "명만 보여드려요." : "";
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
