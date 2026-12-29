package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.OutcomeRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionLedger.Entry;
import com.fitcore.api.domain.trainer.sessions.PtSessionLedger.Event;
import com.fitcore.api.domain.trainer.sessions.PtSessionLedger.Kind;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.PastLesson;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.PastLessons;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.Settlement;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.Settlements;
import com.fitcore.api.domain.trainer.sessions.PtSettlementGate.Party;

/**
 * 일시정지되거나 끝난 연결의 정산. 멈추기 전에 이미 끝났는데 결과가 없는 확정 수업에만 결과를 한 번 기록한다. 등록, 정정,
 * 예약 변경은 할 수 없다. 결과는 V25 원장에 그대로 더하므로 재개한 뒤에도 횟수가 이어진다.
 *
 * <p>격리 수준과 쓰기 순서, 차감 규칙은 {@link PtSessionService} 와 같다. 그쪽 권한 확인은 활성 연결만 통과시키므로 함께 쓸 수
 * 없다.
 */
@Service
@PtSessionsEnabled
@RequiredArgsConstructor
public class PtSettlementService {
    static final int MAX_UNPROCESSED = 20;
    static final int MAX_PAGE_SIZE = 50;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final PtSettlementGate gate;
    private final ObjectProvider<PtSessionAppointments> appointments;
    private final NamedParameterJdbcTemplate jdbc;
    private Clock clock = Clock.systemUTC();

    /** 이 사용자의 멈춘 연결. 최근에 연결한 것부터. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Settlements list(int page, int size) {
        requirePage(page, size);
        List<Party> stopped = gate.stoppedLinks();
        return new Settlements(page(stopped, page, size).stream().map(party -> view(load(party))).toList(),
            hasNext(stopped, page, size));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Settlement settlement(String linkId) {
        return view(load(gate.requireParty(linkId)));
    }

    /** 멈추기 전에 끝난 확정 수업 전부와 그 결과. 최신순. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PastLessons lessons(String linkId, int page, int size) {
        requirePage(page, size);
        State state = load(gate.requireParty(linkId));
        Map<String, String> outcomes = new HashMap<>();
        state.events().stream().filter(state.ledger()::effective).map(Event::entry)
            .filter(entry -> entry.appointmentId() != null)
            .forEach(entry -> outcomes.put(entry.appointmentId(), entry.kind().name()));
        return new PastLessons(page(state.lessons(), page, size).stream()
            .map(lesson -> new PastLesson(view(lesson), outcomes.get(lesson.id()))).toList(),
            hasNext(state.lessons(), page, size));
    }

    /** 순서는 권한과 잠금, 재요청, 버전, 수업, 기록. 재요청은 원래 버전으로 오므로 버전보다 먼저 본다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Settlement recordOutcome(String linkId, String appointmentId, OutcomeRequest request) {
        Kind outcome = Kind.valueOf(request.outcome());
        long version = request.version().longValueExact();
        long appointmentVersion = request.appointmentVersion().longValueExact();
        String requestId = request.requestId().toLowerCase(Locale.ROOT);

        Party party = gate.lockTrainer(linkId);
        State state = load(party);
        Optional<Event> sent = state.ledger().request(requestId);
        if (sent.isPresent()) {
            Entry entry = sent.get().entry();
            if (sent.get().version() != version + 1 || entry.kind() != outcome
                || !entry.appointmentId().equals(appointmentId) || entry.appointmentVersion() != appointmentVersion) {
                throw PtSessionGate.error(HttpStatus.CONFLICT);
            }
            return view(state);
        }
        if (state.ledger().version() != version) {
            throw PtSessionGate.error(HttpStatus.CONFLICT);
        }
        // DB collation 이 대소문자를 구분하지 않을 수 있어 정확히 같은 ID 인지 한 번 더 본다.
        Appointment lesson = requireAppointments().lock(linkId, appointmentId)
            .filter(found -> found.linkId().equals(linkId) && found.id().equals(appointmentId))
            .orElseThrow(() -> PtSessionGate.error(HttpStatus.NOT_FOUND));
        if (lesson.version() != appointmentVersion || !finished(lesson, party) || !state.unprocessed(lesson)) {
            throw PtSessionGate.error(HttpStatus.CONFLICT);
        }
        insert(party, version + 1, requestId, new Entry(outcome, 1,
            outcome == Kind.COMPLETED ? charge(state.ledger(), lesson) : 0, lesson.id(), appointmentVersion,
            lesson.endsAt(), null, null));
        return view(load(party));
    }

    // ---- 규칙 ----

    /** 한 연결의 원장과, 멈추기 전에 끝난 확정 수업(최신순). */
    private record State(Party party, List<Event> events, PtSessionLedger ledger, List<Appointment> lessons) {
        /**
         * 결과가 없고, 멈춘 뒤에 결과를 기록한 적도 없는 수업. 멈춘 뒤의 결과는 누가 정정해도 다시 기록할 수 없다. 원장 시각은
         * 밀리초까지만 저장된다.
         */
        boolean unprocessed(Appointment lesson) {
            Instant stopped = party.stoppedAt().truncatedTo(ChronoUnit.MILLIS);
            return !ledger.recordedAppointments().contains(lesson.id())
                && events.stream().noneMatch(event -> event.entry().kind() != Kind.REVERSAL
                    && lesson.id().equals(event.entry().appointmentId()) && !event.createdAt().isBefore(stopped));
        }
    }

    /** 멈춘 시각과 종료 시각이 같으면 끝난 것이다. 멈춘 시각이 잘못 저장돼 미래여도 아직 끝나지 않은 수업은 열지 않는다. */
    private boolean finished(Appointment lesson, Party party) {
        return lesson.status() == Status.CONFIRMED && !lesson.endsAt().isAfter(party.stoppedAt())
            && !lesson.endsAt().isAfter(clock.instant());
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

    // ---- 조회 ----

    private State load(Party party) {
        List<Event> events = jdbc.query("SELECT event_id, ledger_version, request_id, kind, quantity, deducted,"
                + " appointment_id, appointment_version, lesson_ended_at, reverses_id, reason, created_at"
                + " FROM trainer_pt_session_events WHERE link_id = :linkId ORDER BY ledger_version",
            new MapSqlParameterSource("linkId", party.linkId()), (rs, row) -> read(rs));
        List<Appointment> lessons = requireAppointments().reserved(party.linkId()).stream()
            .filter(lesson -> finished(lesson, party))
            .sorted(Comparator.comparing(Appointment::startsAt).thenComparing(Appointment::id).reversed()).toList();
        return new State(party, events, new PtSessionLedger(events), lessons);
    }

    /** 어댑터가 정확히 하나 있어야 한다. 예약을 볼 수 없으면 숫자를 추정하지 않는다. */
    private PtSessionAppointments requireAppointments() {
        PtSessionAppointments source = appointments.getIfUnique();
        if (source == null) {
            throw PtSessionGate.error(HttpStatus.SERVICE_UNAVAILABLE);
        }
        return source;
    }

    private static void requirePage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw PtSessionGate.error(HttpStatus.BAD_REQUEST);
        }
    }

    private static <T> List<T> page(List<T> all, int page, int size) {
        return all.stream().skip((long) page * size).limit(size).toList();
    }

    private static boolean hasNext(List<?> all, int page, int size) {
        return all.size() > (page + 1L) * size;
    }

    // ---- 저장과 변환 ----

    private void insert(Party party, long version, String requestId, Entry entry) {
        jdbc.update("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
                + " trainer_id, kind, quantity, deducted, appointment_id, appointment_version, lesson_ended_at,"
                + " created_at) VALUES (:id, :linkId, :version, :requestId, :memberId, :trainerId, :kind, :quantity,"
                + " :deducted, :appointmentId, :appointmentVersion, :lessonEndedAt, :now)",
            new MapSqlParameterSource("id", UUID.randomUUID().toString())
                .addValue("linkId", party.linkId())
                .addValue("version", version)
                .addValue("requestId", requestId)
                .addValue("memberId", party.memberId())
                .addValue("trainerId", party.trainerId())
                .addValue("kind", entry.kind().name())
                .addValue("quantity", entry.quantity())
                .addValue("deducted", entry.deducted())
                .addValue("appointmentId", entry.appointmentId())
                .addValue("appointmentVersion", entry.appointmentVersion())
                .addValue("lessonEndedAt", LocalDateTime.ofInstant(entry.lessonEndedAt(), ZoneOffset.UTC))
                .addValue("now", LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC)));
    }

    private static Event read(ResultSet rs) throws SQLException {
        LocalDateTime lessonEndedAt = rs.getObject("lesson_ended_at", LocalDateTime.class);
        return new Event(rs.getString("event_id"), rs.getLong("ledger_version"), rs.getString("request_id"),
            new Entry(Kind.valueOf(rs.getString("kind")), rs.getInt("quantity"), rs.getInt("deducted"),
                rs.getString("appointment_id"), rs.getObject("appointment_version", Long.class),
                lessonEndedAt == null ? null : lessonEndedAt.toInstant(ZoneOffset.UTC),
                rs.getString("reverses_id"), rs.getString("reason")),
            rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private static Settlement view(State state) {
        Party party = state.party();
        PtSessionLedger ledger = state.ledger();
        List<Appointment> unprocessed = state.lessons().stream().filter(state::unprocessed).toList();
        return new Settlement(party.linkId(), party.applicationId(), party.ended() ? "ENDED" : "PAUSED",
            kst(party.linkedAt()), kst(party.stoppedAt()),
            ledger.version(), ledger.registered(), ledger.completed(), ledger.deducted(), ledger.remaining(),
            unprocessed.stream().limit(MAX_UNPROCESSED).map(PtSettlementService::view).toList(), unprocessed.size());
    }

    private static String kst(Instant time) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atZone(PtSessionAppointments.KST));
    }

    private static AppointmentView view(Appointment lesson) {
        return new AppointmentView(lesson.id(), lesson.linkId(), lesson.date().toString(),
            TIME.format(lesson.startTime()), TIME.format(lesson.endTime()), lesson.status().name(), lesson.version());
    }
}
