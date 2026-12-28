package com.fitcore.api.domain.trainer.integration;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Fallback;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.sessions.PtSessionAppointments;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/**
 * V25 횟수 원장이 V24 예약을 읽고 잠그는 운영 구현. V24 테이블을 읽기만 한다.
 *
 * <p>PtAppointmentService.list 는 42일까지만 답하고 행을 잠그지 않아 쓸 수 없다. 권한은 PtSessionGate 가 이미 확인했고,
 * 확정·종료·버전은 PtSessionService 가 여기서 돌려준 값으로 판단한다.
 *
 * <p>V24 의 잠금 순서는 계정, 연결, PT 참가자, 예약이고 V25 는 여기서 참가자만 건너뛴다. 예약을 쥔 뒤에는 앞의 것을 더
 * 잠그지 않으므로 순환이 생기지 않는다. 트랜잭션 없이 부르면 잠금이 바로 풀리므로 예외로 거절한다.
 *
 * <p>Fallback 이라 다른 구현이 하나 있으면 그쪽을 쓴다. PtSessionTest 가 대역을 함께 등록하는데, 그냥 두면 구현이 둘이 되어
 * 모두 503 이 된다. 다른 구현이 둘 이상이면 여전히 503 이다.
 */
@Component
@Fallback
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
@ConditionalOnProperty(
    name = {"fit.trainer.enabled", "fit.trainer.pt.enabled", "fit.trainer.pt.sessions.enabled"}, havingValue = "true")
class PtSessionBridge implements PtSessionAppointments {
    private static final String SELECT = "SELECT appointment_id, link_id, appointment_date, start_time, end_time, status,"
        + " version FROM trainer_pt_appointments WHERE link_id = :linkId";

    private final NamedParameterJdbcTemplate jdbc;

    @Override
    public List<Appointment> reserved(String linkId) {
        return jdbc.query(SELECT + " AND status IN ('PENDING', 'CONFIRMED')",
            new MapSqlParameterSource("linkId", linkId), (rs, row) -> read(rs));
    }

    @Override
    public Optional<Appointment> lock(String linkId, String appointmentId) {
        return PtSessionLocks.acquire(() -> jdbc.query(SELECT + " AND appointment_id = :id FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId).addValue("id", appointmentId), (rs, row) -> read(rs)))
            .stream().findFirst();
    }

    /** 날짜와 시각은 KST 벽시계 값 그대로다. 서버나 DB 시간대로 바꾸지 않는다. */
    private static Appointment read(ResultSet rs) throws SQLException {
        return new Appointment(rs.getString("appointment_id"), rs.getString("link_id"),
            rs.getObject("appointment_date", LocalDate.class), rs.getObject("start_time", LocalTime.class),
            rs.getObject("end_time", LocalTime.class), Status.valueOf(rs.getString("status")), rs.getLong("version"));
    }
}
