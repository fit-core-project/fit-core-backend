package com.fitcore.api.domain.trainer.desk;

import lombok.RequiredArgsConstructor;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.response.RoutineFinalResponse;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Accepted;
import com.fitcore.api.domain.trainer.desk.DeskDtos.DecisionRequest;
import com.fitcore.api.domain.trainer.desk.DeskDtos.DeliveryList;
import com.fitcore.api.domain.trainer.desk.DeskDtos.DeliveryView;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Inbox;
import com.fitcore.api.domain.trainer.desk.DeskDtos.InboxItem;
import com.fitcore.api.domain.trainer.desk.DeskDtos.SendRequest;
import com.fitcore.api.domain.trainer.desk.DeskException.Reason;
import com.fitcore.api.domain.trainer.desk.DeskGate.Party;
import com.fitcore.api.domain.trainer.desk.DeskGate.Role;
import com.fitcore.api.domain.trainer.link.service.RoutineHandover;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/**
 * 이미 연결된 회원에게 코드 없이 루틴을 보낸다. 회원이 저장하기 전에는 회원의 루틴에 아무것도 생기지 않는다.
 *
 * <p>내용은 보낼 때 정해져, 회원은 본 그대로를 저장한다. 무엇을 넘길 수 있는지는 초대 코드와 같은 규칙(RoutineHandover)이
 * 정한다. 원본을 지우거나 바꿔도 이미 보낸 것은 그대로다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
class DeskDeliveryService {
    static final int MAX_PENDING = 20;
    private static final int MAX_LISTED = 50;
    private static final int MAX_ID_LENGTH = 36;
    /** 저장 칸(TEXT)보다 조금 작게 둔다. 회원이 저장할 때 크기 때문에 실패하지 않게 보낼 때 거른다. */
    private static final int MAX_PAYLOAD_BYTES = 60_000;
    private static final String SELECT = "SELECT delivery_id, link_id, source_final_id, payload, exercise_count,"
        + " estimated_minutes, status, version, copied_final_id, created_at, decided_at FROM trainer_desk_deliveries"
        + " WHERE link_id = :linkId";

    private final DeskGate gate;
    private final RoutineHandover routines;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    private enum Status { PENDING, ACCEPTED, DECLINED, WITHDRAWN }

    private record Row(String id, String linkId, String sourceFinalId, String payload, int exerciseCount, int minutes,
                       Status status, long version, String copiedFinalId, Instant sentAt, Instant decidedAt) {
        DeliveryView view() {
            return new DeliveryView(id, linkId, sourceFinalId, status.name(), version, exerciseCount, minutes, sentAt,
                decidedAt);
        }
    }

    // ---- 트레이너 ----

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DeliveryView send(String linkId, SendRequest request) {
        Party party = gate.lock(linkId, Role.TRAINER);
        String requestId = DeskInput.requestId(request.requestId());
        String routineId = request.routineFinalId();
        if (routineId == null || routineId.isBlank() || routineId.length() > MAX_ID_LENGTH) throw DeskInput.invalid();

        Optional<Row> sent = query(" AND request_id = :requestId", params(linkId).addValue("requestId", requestId));
        if (sent.isPresent()) {
            if (!sent.get().sourceFinalId().equals(routineId)) throw new DeskException(Reason.REQUEST_REUSED);
            return sent.get().view();
        }
        Integer pending = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_desk_deliveries"
            + " WHERE link_id = :linkId AND status = 'PENDING'", params(linkId), Integer.class);
        if (pending != null && pending >= MAX_PENDING) throw new DeskException(Reason.LIMIT);

        FinalRoutinePayload routine = routines.prepare(routineId, party.trainerId());
        String payload = write(routine);
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) throw DeskInput.invalid();
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_desk_deliveries (delivery_id, link_id, request_id, source_final_id, payload,"
                + " exercise_count, estimated_minutes, status, version, created_at)"
                + " VALUES (:id, :linkId, :requestId, :routineId, :payload, :exercises, :minutes, 'PENDING', 1, :now)",
            params(linkId).addValue("id", id).addValue("requestId", requestId).addValue("routineId", routineId)
                .addValue("payload", payload).addValue("exercises", routine.getRoutineBlocks().size())
                .addValue("minutes", routine.getTotalEstimatedTime()).addValue("now", utcNow()));
        return find(linkId, id).view();
    }

    @Transactional(readOnly = true)
    public DeliveryList sent(String linkId) {
        gate.require(linkId, Role.TRAINER);
        return new DeliveryList(list(linkId, "").stream().map(Row::view).toList());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DeliveryView withdraw(String linkId, String id, DecisionRequest request) {
        gate.lock(linkId, Role.TRAINER);
        long version = DeskInput.version(request.version());
        decide(requirePending(lockRow(linkId, id), version), Status.WITHDRAWN, null);
        return find(linkId, id).view();
    }

    // ---- 회원 ----

    /** 아직 정하지 않은 것만. 트레이너의 원본 ID 는 주지 않는다. */
    @Transactional(readOnly = true)
    public Inbox inbox(String linkId) {
        gate.require(linkId, Role.MEMBER);
        return new Inbox(list(linkId, " AND status = 'PENDING'").stream().map(row -> new InboxItem(row.id(),
            row.linkId(), row.version(), row.sentAt(), row.minutes(), read(row.payload()).getRoutineBlocks())).toList());
    }

    /** 한 번만 복사한다. 같은 버전의 재요청은 처음 만든 루틴을 돌려준다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Accepted accept(String linkId, String id, DecisionRequest request) {
        Party party = gate.lock(linkId, Role.MEMBER);
        long version = DeskInput.version(request.version());
        Row row = lockRow(linkId, id);
        if (row.status() == Status.ACCEPTED && row.version() == version + 1) {
            return new Accepted(id, routines.find(row.copiedFinalId(), party.memberId())
                .orElseThrow(DeskDeliveryService::notFound));
        }
        requirePending(row, version);
        RoutineFinalResponse copy = routines.save(read(row.payload()), party.memberId());
        decide(row, Status.ACCEPTED, copy.getRoutineFinalId());
        return new Accepted(id, copy);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void decline(String linkId, String id, DecisionRequest request) {
        gate.lock(linkId, Role.MEMBER);
        long version = DeskInput.version(request.version());
        decide(requirePending(lockRow(linkId, id), version), Status.DECLINED, null);
    }

    // ----

    private static Row requirePending(Row row, long version) {
        if (row.status() != Status.PENDING || row.version() != version) throw new DeskException(Reason.CONFLICT);
        return row;
    }

    private void decide(Row row, Status status, String copiedFinalId) {
        int changed = jdbc.update("UPDATE trainer_desk_deliveries SET status = :status, version = version + 1,"
                + " copied_final_id = :copy, decided_at = :now"
                + " WHERE delivery_id = :id AND link_id = :linkId AND version = :version AND status = 'PENDING'",
            params(row.linkId()).addValue("id", row.id()).addValue("status", status.name())
                .addValue("copy", copiedFinalId).addValue("version", row.version()).addValue("now", utcNow()));
        if (changed != 1) throw new DeskException(Reason.CONFLICT);
    }

    private Row lockRow(String linkId, String id) {
        if (!DeskInput.isId(id)) throw notFound();
        return PtSessionLocks.acquire(() -> query(" AND delivery_id = :id FOR UPDATE", params(linkId).addValue("id", id)))
            .orElseThrow(DeskDeliveryService::notFound);
    }

    private Row find(String linkId, String id) {
        return query(" AND delivery_id = :id", params(linkId).addValue("id", id))
            .orElseThrow(DeskDeliveryService::notFound);
    }

    private Optional<Row> query(String condition, MapSqlParameterSource params) {
        return jdbc.query(SELECT + condition, params, (rs, row) -> row(rs)).stream().findFirst();
    }

    private List<Row> list(String linkId, String condition) {
        return jdbc.query(SELECT + condition + " ORDER BY created_at DESC, delivery_id LIMIT " + MAX_LISTED,
            params(linkId), (rs, row) -> row(rs));
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getString("delivery_id"), rs.getString("link_id"), rs.getString("source_final_id"),
            rs.getString("payload"), rs.getInt("exercise_count"), rs.getInt("estimated_minutes"),
            Status.valueOf(rs.getString("status")), rs.getLong("version"), rs.getString("copied_final_id"),
            instant(rs.getObject("created_at", LocalDateTime.class)),
            instant(rs.getObject("decided_at", LocalDateTime.class)));
    }

    private String write(FinalRoutinePayload routine) {
        try {
            return objectMapper.writeValueAsString(routine);
        } catch (JsonProcessingException e) {
            throw unreadable();
        }
    }

    private FinalRoutinePayload read(String payload) {
        try {
            return objectMapper.readValue(payload, FinalRoutinePayload.class);
        } catch (JsonProcessingException e) {
            throw unreadable();
        }
    }

    /** 원인을 붙이지 않는다. Jackson 의 메시지에는 루틴 내용이 들어간다. */
    private static IllegalStateException unreadable() {
        return new IllegalStateException("desk delivery payload is not readable");
    }

    private static MapSqlParameterSource params(String linkId) {
        return new MapSqlParameterSource("linkId", linkId);
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private static Instant instant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    private static DeskException notFound() {
        return new DeskException(Reason.NOT_FOUND);
    }
}
