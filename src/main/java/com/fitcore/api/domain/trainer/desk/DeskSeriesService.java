package com.fitcore.api.domain.trainer.desk;

import lombok.RequiredArgsConstructor;

import java.nio.charset.StandardCharsets;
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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.desk.DeskDtos.Occurrence;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Series;
import com.fitcore.api.domain.trainer.desk.DeskDtos.SeriesPreview;
import com.fitcore.api.domain.trainer.desk.DeskDtos.SeriesRequest;
import com.fitcore.api.domain.trainer.desk.DeskException.Reason;
import com.fitcore.api.domain.trainer.desk.DeskGate.Party;
import com.fitcore.api.domain.trainer.desk.DeskGate.Role;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.CreateRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentView;

/**
 * 매주 반복하는 PT 제안. 한 날짜라도 겹치면 하나도 만들지 않는다. 겹친 날짜를 서버가 알아서 빼지 않고 트레이너가 고르게 한다.
 *
 * <p>수업은 모두 PtAppointmentService 로 만든다. 잠금, 겹침, 지난 시각의 규칙이 한 곳에만 있고, 회원은 평소처럼 하나씩
 * 수락하거나 거절한다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
class DeskSeriesService {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int MAX_WEEKS = 12;
    private static final int MAX_LESSONS = 36;
    private static final int MAX_DAYS_AHEAD = 180;
    private static final Map<String, DayOfWeek> DAYS = Map.of("MON", DayOfWeek.MONDAY, "TUE", DayOfWeek.TUESDAY,
        "WED", DayOfWeek.WEDNESDAY, "THU", DayOfWeek.THURSDAY, "FRI", DayOfWeek.FRIDAY, "SAT", DayOfWeek.SATURDAY,
        "SUN", DayOfWeek.SUNDAY);

    private final DeskGate gate;
    private final TrainerLinks links;
    private final ObjectProvider<PtAppointmentService> calendar;
    private final NamedParameterJdbcTemplate jdbc;

    private Clock clock = Clock.system(KST);

    /** @param dates 제외한 날짜를 뺀, 예약할 날짜. 이른 날부터 */
    private record Plan(LocalDate startDate, LocalTime start, LocalTime end, List<LocalDate> dates, String hash) {
        /** 시계를 보지 않는다. 자정을 넘겨 다시 온 같은 요청도 처음 결과를 받아야 한다. */
        static Plan parse(SeriesRequest request) {
            LocalDate startDate = DeskInput.date(request.startDate());
            int weeks = DeskInput.integer(request.weeks(), 1, MAX_WEEKS);
            LocalTime start = DeskInput.time(request.startTime());
            LocalTime end = DeskInput.time(request.endTime());
            if (!start.isBefore(end) || request.daysOfWeek() == null || request.daysOfWeek().isEmpty()) {
                throw DeskInput.invalid();
            }
            Set<DayOfWeek> days = new TreeSet<>();
            for (String name : request.daysOfWeek()) {
                DayOfWeek day = name == null ? null : DAYS.get(name);
                if (day == null) throw DeskInput.invalid();
                days.add(day);
            }
            List<LocalDate> dates = new ArrayList<>(startDate.datesUntil(startDate.plusWeeks(weeks))
                .filter(date -> days.contains(date.getDayOfWeek())).toList());
            for (String skipped : request.skipDates() == null ? List.<String>of() : request.skipDates()) {
                // 반복에 없는 날짜는 잘못 고른 것이다. 넘어가면 빼려던 수업이 예약된다.
                if (!dates.remove(DeskInput.date(skipped))) throw DeskInput.invalid();
            }
            if (dates.isEmpty() || dates.size() > MAX_LESSONS) throw DeskInput.invalid();
            return new Plan(startDate, start, end, List.copyOf(dates), sha256(start + "|" + end + "|" + dates));
        }

        void requireStartWithin(LocalDate today) {
            if (startDate.isBefore(today) || startDate.isAfter(today.plusDays(MAX_DAYS_AHEAD))) throw DeskInput.invalid();
        }

        boolean past(LocalDate date, LocalDateTime now) {
            return !date.atTime(start).isAfter(now);
        }
    }

    private record Stored(String seriesId, String hash) {
    }

    /** 저장하지 않고 잠그지도 않는다. 그 사이 바뀔 수 있으므로 예약할 때 다시 확인한다. */
    @Transactional(readOnly = true)
    public SeriesPreview preview(String linkId, SeriesRequest request) {
        Party party = gate.require(linkId, Role.TRAINER);
        requireCalendar();
        Plan plan = Plan.parse(request);
        LocalDateTime now = now();
        plan.requireStartWithin(now.toLocalDate());
        Set<LocalDate> taken = taken(party, plan);
        List<Occurrence> occurrences = plan.dates().stream().map(date -> new Occurrence(date.toString(),
            plan.past(date, now) ? "PAST" : taken.contains(date) ? "OVERLAP" : null)).toList();
        return new SeriesPreview(occurrences, (int) occurrences.stream().filter(day -> day.conflict() != null).count());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Series create(String linkId, SeriesRequest request) {
        gate.lock(linkId, Role.TRAINER);
        PtAppointmentService lessons = requireCalendar();
        String requestId = DeskInput.requestId(request.requestId());
        Plan plan = Plan.parse(request);
        Optional<Stored> sent = find(linkId, requestId);
        if (sent.isPresent()) {
            if (!sent.get().hash().equals(plan.hash())) throw new DeskException(Reason.REQUEST_REUSED);
            return new Series(sent.get().seriesId(), linkId, lessons(linkId, sent.get().seriesId()));
        }
        LocalDateTime now = now();
        plan.requireStartWithin(now.toLocalDate());
        if (plan.past(plan.dates().getFirst(), now)) throw DeskInput.invalid();

        String seriesId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_desk_series (series_id, link_id, request_id, request_hash, created_at)"
                + " VALUES (:seriesId, :linkId, :requestId, :hash, :now)",
            new MapSqlParameterSource("seriesId", seriesId).addValue("linkId", linkId).addValue("requestId", requestId)
                .addValue("hash", plan.hash())
                .addValue("now", LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS)));
        List<PtAppointmentView> created = plan.dates().stream().map(date -> propose(lessons, linkId, plan, date)).toList();
        jdbc.batchUpdate("INSERT INTO trainer_desk_series_lessons (series_id, appointment_id) VALUES (:seriesId, :id)",
            created.stream().map(lesson -> new MapSqlParameterSource("seriesId", seriesId).addValue("id", lesson.id()))
                .toArray(MapSqlParameterSource[]::new));
        return new Series(seriesId, linkId, created);
    }

    /** 겹치면 여기서 던진 예외가 앞에서 만든 수업까지 모두 되돌린다. */
    private static PtAppointmentView propose(PtAppointmentService lessons, String linkId, Plan plan, LocalDate date) {
        try {
            return lessons.create(linkId, new CreateRequest(date.toString(), plan.start().toString(), plan.end().toString()));
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().value() == HttpStatus.CONFLICT.value()) throw new DeskException(Reason.SERIES_CONFLICT);
            throw e;
        }
    }

    /**
     * 두 사람 중 하나라도 이미 수업이 있는 날짜. 예약할 때의 규칙(PtAppointmentStore.overlappingLinkIds)과 같고, 끝난 연결에
     * 남은 일정은 자리를 차지하지 않는다.
     */
    private Set<LocalDate> taken(Party party, Plan plan) {
        Map<String, List<LocalDate>> byLink = jdbc.query("SELECT link_id, appointment_date FROM trainer_pt_appointments"
                + " WHERE appointment_date IN (:dates) AND start_time < :end AND end_time > :start"
                + " AND status IN ('PENDING', 'CONFIRMED') AND (trainer_id IN (:people) OR member_id IN (:people))",
                new MapSqlParameterSource("dates", plan.dates()).addValue("start", plan.start()).addValue("end", plan.end())
                    .addValue("people", List.of(party.trainerId(), party.memberId())),
                (rs, row) -> Map.entry(rs.getString("link_id"), rs.getObject("appointment_date", LocalDate.class)))
            .stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        return byLink.entrySet().stream().filter(entry -> links.active(entry.getKey()))
            .flatMap(entry -> entry.getValue().stream()).collect(Collectors.toSet());
    }

    private Optional<Stored> find(String linkId, String requestId) {
        return jdbc.query("SELECT series_id, request_hash FROM trainer_desk_series"
                + " WHERE link_id = :linkId AND request_id = :requestId",
            new MapSqlParameterSource("linkId", linkId).addValue("requestId", requestId),
            (rs, row) -> new Stored(rs.getString("series_id"), rs.getString("request_hash"))).stream().findFirst();
    }

    /** 이 묶음의 수업을 지금 상태로. V24 와 V52 는 콜레이션이 다를 수 있어 조인하지 않는다. */
    private List<PtAppointmentView> lessons(String linkId, String seriesId) {
        List<String> ids = jdbc.queryForList("SELECT appointment_id FROM trainer_desk_series_lessons"
            + " WHERE series_id = :seriesId", new MapSqlParameterSource("seriesId", seriesId), String.class);
        return jdbc.query("SELECT appointment_id, appointment_date, start_time, end_time, status, version"
                + " FROM trainer_pt_appointments WHERE link_id = :linkId AND appointment_id IN (:ids)"
                + " ORDER BY appointment_date, start_time, appointment_id",
            new MapSqlParameterSource("linkId", linkId).addValue("ids", ids),
            (rs, row) -> new PtAppointmentView(rs.getString("appointment_id"), linkId,
                rs.getObject("appointment_date", LocalDate.class).toString(),
                rs.getObject("start_time", LocalTime.class).toString(),
                rs.getObject("end_time", LocalTime.class).toString(), rs.getString("status"), rs.getLong("version")));
    }

    private PtAppointmentService requireCalendar() {
        PtAppointmentService service = calendar.getIfAvailable();
        if (service == null) throw new DeskException(Reason.PT_UNAVAILABLE);
        return service;
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), KST);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
