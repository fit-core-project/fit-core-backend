package com.fitcore.api.domain.trainer.desk;

import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.desk.DeskDtos.LessonGroup;
import com.fitcore.api.domain.trainer.desk.DeskDtos.LessonView;
import com.fitcore.api.domain.trainer.desk.DeskDtos.MemberView;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Overview;
import com.fitcore.api.domain.trainer.membership.Membership;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;

/**
 * 트레이너가 지금 연결된 회원 전체의 수업과, 아직 처리하지 않은 일을 한 번에 본다. 읽기만 한다.
 *
 * <p>REPEATABLE_READ 로 권한과 수업을 같은 시점에서 본다. 쿼리 수는 회원 수와 관계없다.
 *
 * <p>PT 테이블은 기능이 꺼져도 있으므로 같은 플래그로 켜지는 빈이 있을 때만 읽는다. 볼 수 없는 숫자는 0 이 아니라 null 이다.
 * V15, V24, V25, V52 는 콜레이션이 다를 수 있어 서로 SQL 로 조인하지 않는다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
class DeskOverviewService {
    static final int MAX_ITEMS = 100;
    private static final int MAX_RANGE_DAYS = 42;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final DeskGate gate;
    private final MembershipService memberships;
    private final ObjectProvider<PtAppointmentService> calendar;
    private final ObjectProvider<PtSessionService> sessions;
    private final NamedParameterJdbcTemplate jdbc;

    private Clock clock = Clock.system(KST);

    private record Lesson(String id, String linkId, LocalDateTime start, LocalDateTime end, boolean confirmed,
                          long version, String outcome, String seriesId) {
        /** 시작 시각이 지난 제안은 확정될 수 없다 (PtAppointmentService.accept). */
        boolean open(LocalDateTime now) {
            return !confirmed && start.isAfter(now);
        }

        /** 끝 시각은 수업에 포함되지 않으므로 정각이면 이미 끝난 것이다. */
        boolean missingOutcome(LocalDateTime now) {
            return confirmed && !end.isAfter(now) && outcome == null;
        }

        boolean within(LocalDate from, LocalDate to) {
            return !start.toLocalDate().isBefore(from) && !start.toLocalDate().isAfter(to);
        }

        LessonView view(LocalDateTime now) {
            return new LessonView(id, linkId, start.toLocalDate().toString(), TIME.format(start), TIME.format(end),
                confirmed ? "CONFIRMED" : "PENDING", version, !confirmed && !start.isAfter(now), outcome, seriesId);
        }
    }

    /** 두 날짜를 모두 비우면 이번 주(월~일)다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview read(String fromText, String toText) {
        String trainerId = gate.requireTrainer();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), KST);
        LocalDate today = now.toLocalDate();
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        boolean thisWeek = fromText == null && toText == null;
        LocalDate from = thisWeek ? monday : DeskInput.date(fromText);
        LocalDate to = thisWeek ? monday.plusDays(6) : DeskInput.date(toText);
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MAX_RANGE_DAYS) throw DeskInput.invalid();

        // linkId 는 역할, epoch, 승인, 동의, 열린 연결이 모두 유효할 때만 있다.
        List<Membership> members = memberships.members().stream().filter(member -> member.linkId() != null).toList();
        List<String> linkIds = members.stream().map(Membership::linkId).toList();
        boolean lessonsOn = calendar.getIfAvailable() != null;
        boolean outcomesOn = lessonsOn && sessions.getIfAvailable() != null;
        List<Lesson> lessons = lessonsOn && !linkIds.isEmpty()
            ? lessons(trainerId, linkIds, from, to, today, outcomesOn) : List.of();

        return new Overview(today.toString(), from.toString(), to.toString(), lessonsOn, outcomesOn,
            members(members, outcomesOn ? ledgerVersions(trainerId, linkIds) : null),
            lessons.stream().filter(lesson -> lesson.within(from, to)).map(lesson -> lesson.view(now)).toList(),
            lessonsOn ? group(lessons.stream().filter(lesson -> lesson.open(now)).toList(), now) : null,
            outcomesOn ? group(lessons.reversed().stream().filter(lesson -> lesson.missingOutcome(now)).toList(), now) : null);
    }

    private static LessonGroup group(List<Lesson> lessons, LocalDateTime now) {
        return new LessonGroup(lessons.size(), lessons.stream().limit(MAX_ITEMS).map(lesson -> lesson.view(now)).toList());
    }

    /** @param ledgerVersions 기록이 하나도 없는 연결은 들어 있지 않다. 수업 기록이 꺼져 있으면 null */
    private static List<MemberView> members(List<Membership> members, Map<String, Long> ledgerVersions) {
        Map<String, Long> names = members.stream()
            .collect(Collectors.groupingBy(Membership::partnerAlias, Collectors.counting()));
        return members.stream().map(member -> new MemberView(member.linkId(), member.partnerAlias(),
            member.createdAt().atZone(KST).toLocalDate().toString(), names.get(member.partnerAlias()) > 1,
            ledgerVersions == null ? null : ledgerVersions.getOrDefault(member.linkId(), 0L))).toList();
    }

    /** 기간 안의 수업, 앞으로의 제안, 결과가 필요할 수 있는 지난 확정 수업. 이른 시각부터. */
    private List<Lesson> lessons(String trainerId, List<String> linkIds, LocalDate from, LocalDate to, LocalDate today,
                                 boolean outcomesOn) {
        Map<String, String> outcomes = outcomesOn ? outcomes(trainerId, linkIds) : Map.of();
        Map<String, String> series = series(linkIds);
        return jdbc.query("SELECT appointment_id, link_id, appointment_date, start_time, end_time, status, version"
                + " FROM trainer_pt_appointments WHERE trainer_id = :trainerId AND link_id IN (:linkIds)"
                + " AND status IN ('PENDING', 'CONFIRMED') AND (appointment_date BETWEEN :from AND :to"
                + " OR (status = 'PENDING' AND appointment_date >= :today)"
                + (outcomesOn ? " OR (status = 'CONFIRMED' AND appointment_date <= :today)" : "") + ")",
            scope(trainerId, linkIds).addValue("from", from).addValue("to", to).addValue("today", today),
            (rs, row) -> {
                String id = rs.getString("appointment_id");
                LocalDate date = rs.getObject("appointment_date", LocalDate.class);
                return new Lesson(id, rs.getString("link_id"), date.atTime(rs.getObject("start_time", LocalTime.class)),
                    date.atTime(rs.getObject("end_time", LocalTime.class)), "CONFIRMED".equals(rs.getString("status")),
                    rs.getLong("version"), outcomes.get(id), series.get(id));
            }).stream().sorted(Comparator.comparing(Lesson::start).thenComparing(Lesson::id)).toList();
    }

    /** 수업별로 지금 유효한 결과. 정정한 결과는 없는 것과 같다 (PtSessionLedger). */
    private Map<String, String> outcomes(String trainerId, List<String> linkIds) {
        return pairs("SELECT e.appointment_id, e.kind FROM trainer_pt_session_events e WHERE e.trainer_id = :trainerId"
            + " AND e.link_id IN (:linkIds) AND e.kind IN ('COMPLETED', 'NO_SHOW') AND NOT EXISTS"
            + " (SELECT 1 FROM trainer_pt_session_events r WHERE r.reverses_id = e.event_id)", scope(trainerId, linkIds));
    }

    private Map<String, String> series(List<String> linkIds) {
        return pairs("SELECT l.appointment_id, l.series_id FROM trainer_desk_series_lessons l"
            + " JOIN trainer_desk_series s ON s.series_id = l.series_id WHERE s.link_id IN (:linkIds)",
            new MapSqlParameterSource("linkIds", linkIds));
    }

    private Map<String, Long> ledgerVersions(String trainerId, List<String> linkIds) {
        if (linkIds.isEmpty()) return Map.of();
        return jdbc.query("SELECT link_id, MAX(ledger_version) AS ledger_version FROM trainer_pt_session_events"
                + " WHERE trainer_id = :trainerId AND link_id IN (:linkIds) GROUP BY link_id", scope(trainerId, linkIds),
                (rs, row) -> Map.entry(rs.getString("link_id"), rs.getLong("ledger_version")))
            .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** 수업 하나에 값은 하나뿐이다. 어긋난 행 하나 때문에 화면 전체가 열리지 않는 일은 없게 한다. */
    private Map<String, String> pairs(String sql, MapSqlParameterSource params) {
        return jdbc.query(sql, params, (rs, row) -> Map.entry(rs.getString(1), rs.getString(2)))
            .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (first, second) -> second));
    }

    private static MapSqlParameterSource scope(String trainerId, List<String> linkIds) {
        return new MapSqlParameterSource("trainerId", trainerId).addValue("linkIds", linkIds);
    }
}
