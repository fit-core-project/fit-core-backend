package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.sessions.PtSessionAppointments.Appointment;
import com.fitcore.api.domain.trainer.sessions.PtSessionAppointments.Status;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.AppointmentView;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.GrantRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.History;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.OutcomeRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.ReversalRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.SessionEvent;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.Summary;
import com.fitcore.api.domain.trainer.sessions.PtSessionGate.Party;
import com.fitcore.api.domain.trainer.sessions.PtSessionLedger.Entry;
import com.fitcore.api.domain.trainer.sessions.PtSessionLedger.Event;
import com.fitcore.api.domain.trainer.sessions.PtSessionLedger.Kind;

/**
 * PT 횟수 등록, 수업 결과, 정정. 예약만으로는 횟수가 줄지 않고, 끝난 확정 수업을 트레이너가 완료로 기록할 때만 준다.
 *
 * <p>읽기는 REPEATABLE_READ 로 권한과 숫자를 같은 시점에서 본다. 쓰기는 READ_COMMITTED 로 잠금을 기다린 뒤의 값을 본다.
 */
@Service
@PtSessionsEnabled
@RequiredArgsConstructor
public class PtSessionService {
    static final int MAX_UNPROCESSED = 20;
    static final int MAX_PAGE_SIZE = 50;
    private static final String EVENTS = "SELECT event_id, ledger_version, request_id, kind, quantity, deducted,"
        + " appointment_id, appointment_version, lesson_ended_at, reverses_id, reason, created_at"
        + " FROM trainer_pt_session_events WHERE link_id = :linkId ORDER BY ledger_version";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final PtSessionGate gate;
    private final ObjectProvider<PtSessionAppointments> appointments;
    private final NamedParameterJdbcTemplate jdbc;
    private Clock clock = Clock.systemUTC();

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Summary summary(String linkId) {
        gate.requireParty(linkId);
        return summarize(linkId, requireAppointments());
    }

    /** 최신순. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(String linkId, int page, int size) {
        gate.requireParty(linkId);
        requireAppointments();
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw PtSessionGate.error(HttpStatus.BAD_REQUEST);
        }
        List<Event> events = jdbc.query(EVENTS + " DESC LIMIT :limit OFFSET :offset",
            new MapSqlParameterSource("linkId", linkId)
                .addValue("limit", size + 1)
                .addValue("offset", (long) page * size), (rs, i) -> read(rs));
        return new History(events.stream().limit(size).map(PtSessionService::view).toList(), events.size() > size);
    }

    /** 등록과 연장. 이미 기록한 수업은 다시 계산하지 않는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Summary grant(String linkId, GrantRequest request) {
        int quantity = request.quantity().intValueExact();
        return post(linkId, request.version().longValueExact(), request.requestId(),
            sent -> sent.kind() == Kind.GRANT && sent.quantity() == quantity,
            (ledger, source) -> new Entry(Kind.GRANT, quantity, 0, null, null, null, null, null));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Summary recordOutcome(String linkId, String appointmentId, OutcomeRequest request) {
        Kind outcome = Kind.valueOf(request.outcome());
        long appointmentVersion = request.appointmentVersion().longValueExact();
        return post(linkId, request.version().longValueExact(), request.requestId(),
            sent -> sent.kind() == outcome && sent.appointmentId().equals(appointmentId)
                && sent.appointmentVersion() == appointmentVersion,
            (ledger, source) -> {
                // DB collation 이 대소문자를 구분하지 않을 수 있어 정확히 같은 ID 인지 한 번 더 본다.
                Appointment lesson = source.lock(linkId, appointmentId)
                    .filter(found -> found.linkId().equals(linkId) && found.id().equals(appointmentId))
                    .orElseThrow(() -> PtSessionGate.error(HttpStatus.NOT_FOUND));
                // 시각은 잠금을 얻은 뒤에 읽는다.
                if (lesson.version() != appointmentVersion || lesson.status() != Status.CONFIRMED
                    || clock.instant().isBefore(lesson.endsAt())
                    || ledger.recordedAppointments().contains(lesson.id())) {
                    throw PtSessionGate.error(HttpStatus.CONFLICT);
                }
                return new Entry(outcome, 1, outcome == Kind.COMPLETED ? charge(ledger, lesson) : 0,
                    lesson.id(), appointmentVersion, lesson.endsAt(), null, null);
            });
    }

    /**
     * 원래 사건은 그대로 두고 상쇄 사건을 더한다. 등록은 잔여가 음수가 되거나, 이미 차감한 수업이 나중 등록으로 넘어가면
     * 정정할 수 없다. 이때는 그 수업의 완료를 먼저 정정해야 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Summary reverse(String linkId, ReversalRequest request) {
        String eventId = request.eventId().toLowerCase(Locale.ROOT);
        return post(linkId, request.version().longValueExact(), request.requestId(),
            sent -> sent.kind() == Kind.REVERSAL && sent.reversesId().equals(eventId)
                && sent.reason().equals(request.reason()),
            (ledger, source) -> {
                Event target = ledger.event(eventId).orElseThrow(() -> PtSessionGate.error(HttpStatus.NOT_FOUND));
                Entry original = target.entry();
                if (!ledger.effective(target) || original.kind() == Kind.GRANT
                    && (ledger.remaining() < original.quantity() || ledger.chargeRestsOnlyOn(target))) {
                    throw PtSessionGate.error(HttpStatus.CONFLICT);
                }
                if (original.appointmentId() != null) {
                    // 수업이 다시 미처리가 되므로 같은 예약을 바꾸는 쪽과 순서를 맞춘다.
                    source.lock(linkId, original.appointmentId());
                }
                return new Entry(Kind.REVERSAL, -original.quantity(), -original.deducted(), original.appointmentId(), null,
                    null, eventId, request.reason());
            });
    }

    /**
     * 모든 쓰기의 공통 순서: 권한과 잠금, 재요청, 버전, 기록. 재요청은 원래 버전으로 오므로 버전보다 먼저 본다.
     *
     * @param sameRequest 저장된 내용이 이 요청으로 만들어진 것인지. 같은 번호로 다른 내용을 보내면 409.
     */
    private Summary post(String linkId, long version, String requestId, Predicate<Entry> sameRequest,
                         BiFunction<PtSessionLedger, PtSessionAppointments, Entry> decide) {
        Party party = gate.lockTrainer(linkId);
        PtSessionAppointments source = requireAppointments();
        PtSessionLedger ledger = ledger(linkId);
        String request = requestId.toLowerCase(Locale.ROOT);
        Optional<Event> sent = ledger.request(request);
        if (sent.isPresent()) {
            if (sent.get().version() != version + 1 || !sameRequest.test(sent.get().entry())) {
                throw PtSessionGate.error(HttpStatus.CONFLICT);
            }
        } else {
            if (ledger.version() != version) {
                throw PtSessionGate.error(HttpStatus.CONFLICT);
            }
            insert(linkId, party, version + 1, request, decide.apply(ledger, source));
        }
        return summarize(linkId, source);
    }

    /** 이 완료로 줄어드는 횟수. 수업이 끝난 뒤에 처음 등록한 횟수에서는 소급해 차감하지 않는다. */
    private static int charge(PtSessionLedger ledger, Appointment lesson) {
        if (!ledger.registeredBy(lesson.endsAt())) {
            return 0;
        }
        if (ledger.remaining() <= 0) {
            throw PtSessionGate.error(HttpStatus.CONFLICT);
        }
        return 1;
    }

    private Summary summarize(String linkId, PtSessionAppointments source) {
        PtSessionLedger ledger = ledger(linkId);
        Instant now = clock.instant();
        LocalDate monday = now.atZone(PtSessionAppointments.KST).toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        List<Appointment> reserved = source.reserved(linkId);
        List<Appointment> confirmed = reserved.stream().filter(lesson -> lesson.status() == Status.CONFIRMED)
            .sorted(Comparator.comparing(Appointment::startsAt).thenComparing(Appointment::id)).toList();
        List<Appointment> upcoming = confirmed.stream().filter(lesson -> lesson.startsAt().isAfter(now)).toList();
        Set<String> recorded = ledger.recordedAppointments();
        List<Appointment> unprocessed = confirmed.reversed().stream()
            .filter(lesson -> !lesson.endsAt().isAfter(now) && !recorded.contains(lesson.id())).toList();
        return new Summary(ledger.version(), ledger.registered(), ledger.completed(), ledger.deducted(),
            ledger.remaining(), upcoming.size(), inWeek(reserved, Status.CONFIRMED, monday),
            inWeek(reserved, Status.PENDING, monday),
            upcoming.isEmpty() ? null : view(upcoming.getFirst()),
            unprocessed.stream().limit(MAX_UNPROCESSED).map(PtSessionService::view).toList(), unprocessed.size());
    }

    private static long inWeek(List<Appointment> reserved, Status status, LocalDate monday) {
        return reserved.stream().filter(lesson -> lesson.status() == status
            && !lesson.date().isBefore(monday) && lesson.date().isBefore(monday.plusWeeks(1))).count();
    }

    /** V24 어댑터가 정확히 하나 있어야 한다. 예약을 볼 수 없으면 숫자를 추정하지 않는다. */
    private PtSessionAppointments requireAppointments() {
        PtSessionAppointments source = appointments.getIfUnique();
        if (source == null) {
            throw PtSessionGate.error(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return source;
    }

    private PtSessionLedger ledger(String linkId) {
        return new PtSessionLedger(
            jdbc.query(EVENTS, new MapSqlParameterSource("linkId", linkId), (rs, i) -> read(rs)));
    }

    private void insert(String linkId, Party party, long version, String requestId, Entry entry) {
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
                + " trainer_id, kind, quantity, deducted, appointment_id, appointment_version, lesson_ended_at,"
                + " reverses_id, reason, created_at) VALUES (:id, :linkId, :version, :requestId, :memberId, :trainerId,"
                + " :kind, :quantity, :deducted, :appointmentId, :appointmentVersion, :lessonEndedAt, :reversesId,"
                + " :reason, :now)",
            new MapSqlParameterSource("id", UUID.randomUUID().toString())
                .addValue("linkId", linkId)
                .addValue("version", version)
                .addValue("requestId", requestId)
                .addValue("memberId", party.memberId())
                .addValue("trainerId", party.trainerId())
                .addValue("kind", entry.kind().name())
                .addValue("quantity", entry.quantity())
                .addValue("deducted", entry.deducted())
                .addValue("appointmentId", entry.appointmentId())
                .addValue("appointmentVersion", entry.appointmentVersion())
                .addValue("lessonEndedAt", utc(entry.lessonEndedAt()))
                .addValue("reversesId", entry.reversesId())
                .addValue("reason", entry.reason())
                .addValue("now", utc(clock.instant().truncatedTo(ChronoUnit.MILLIS))));
    }

    private static LocalDateTime utc(Instant time) {
        return time == null ? null : LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    private static Instant instant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    private static Event read(ResultSet rs) throws SQLException {
        return new Event(rs.getString("event_id"), rs.getLong("ledger_version"), rs.getString("request_id"),
            new Entry(Kind.valueOf(rs.getString("kind")), rs.getInt("quantity"), rs.getInt("deducted"),
                rs.getString("appointment_id"), rs.getObject("appointment_version", Long.class),
                instant(rs.getObject("lesson_ended_at", LocalDateTime.class)),
                rs.getString("reverses_id"), rs.getString("reason")),
            instant(rs.getObject("created_at", LocalDateTime.class)));
    }

    private static SessionEvent view(Event event) {
        Entry entry = event.entry();
        return new SessionEvent(event.id(), entry.kind().name(), entry.appointmentId(), entry.reversesId(),
            entry.quantity(), entry.deducted(), entry.reason(),
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(event.createdAt().atZone(PtSessionAppointments.KST)));
    }

    private static AppointmentView view(Appointment lesson) {
        return new AppointmentView(lesson.id(), lesson.linkId(), lesson.date().toString(),
            TIME.format(lesson.startTime()), TIME.format(lesson.endTime()), lesson.status().name(), lesson.version());
    }
}
