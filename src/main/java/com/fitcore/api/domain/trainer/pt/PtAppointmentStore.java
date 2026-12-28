package com.fitcore.api.domain.trainer.pt;

import lombok.RequiredArgsConstructor;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/**
 * V24 두 테이블의 SQL 과 예약 잠금. 누가 볼 수 있는지는 판단하지 않는다.
 *
 * <p>잠금 순서는 MembershipStore, CoachingGate 와 같은 계정(ID 순), 연결이고, 그다음이 PT 참가자(ID 순)와 일정이다.
 *
 * <p>JPA 로 잠그다 실패해도 JDBC 와 같은 Spring 예외가 나오도록 Repository 로 둔다. JDBC 로 잠그는 문장은 PtSessionLocks
 * 로 감싼다. 그러지 않으면 MariaDB 의 잠금 대기 시간 초과가 409 가 아니라 500 이 된다.
 */
@Repository
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"fit.trainer.enabled", "fit.trainer.pt.enabled"}, havingValue = "true")
class PtAppointmentStore {
    private static final String SELECT = "SELECT appointment_id, link_id, appointment_date, start_time, end_time, status,"
        + " version FROM trainer_pt_appointments WHERE link_id = :linkId";

    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;

    enum Status { PENDING, CONFIRMED, DECLINED, CANCELLED }

    record Appointment(String id, String linkId, PtSlot slot, Status status, long version) {
        Appointment changed(Status next, PtSlot nextSlot) {
            return new Appointment(id, linkId, nextSlot, next, version + 1);
        }
    }

    // ---- 잠금. READ_COMMITTED 트랜잭션에서 부른다. ----

    /**
     * 정지, SERVICE 철회, 연결 해제가 바꾸는 행을 커밋까지 잡아 둔다. 계정은 공유 잠금만 한다. 연결 해제가 연결 행을 쥔
     * 채 외래 키 확인으로 계정에 공유 잠금을 걸기 때문에, 배타 잠금을 쥐고 연결을 기다리면 InnoDB 에서 교착된다.
     * 그 사이 제3의 요청이 같은 계정에 배타 잠금을 기다리고 있으면 공유 잠금이어도 교착될 수 있다. 그때는 컨트롤러가 409 로 답한다.
     * 공유 잠금 문법은 DB 마다 달라 Hibernate 에 맡긴다 (H2 에서는 FOR UPDATE).
     */
    void lockAccountsAndLink(String trainerId, String memberId, String linkId) {
        Stream.of(trainerId, memberId).sorted().forEach(userId ->
            entityManager.createQuery("select u.userId from UserProfileEntity u where u.userId = :userId", String.class)
                .setParameter("userId", userId)
                .setLockMode(LockModeType.PESSIMISTIC_READ)
                .getResultList());
        PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT link_id FROM trainer_links WHERE link_id = :linkId FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId), String.class));
    }

    /**
     * 두 사람의 다른 연결에서 오는 예약까지 한 줄로 세운다. 행이 없으면 만들면서 잠근다. 일반 INSERT 의 중복 오류는 공유
     * 잠금을 남겨 이어지는 FOR UPDATE 끼리 교착되므로 쓰지 않는다.
     */
    void lockParticipants(String trainerId, String memberId) {
        Stream.of(trainerId, memberId).sorted().forEach(userId -> {
            MapSqlParameterSource params = new MapSqlParameterSource("userId", userId);
            PtSessionLocks.acquire(() -> jdbc.update("INSERT INTO trainer_pt_participants (user_id) VALUES (:userId)"
                + " ON DUPLICATE KEY UPDATE user_id = user_id", params));
            PtSessionLocks.acquire(() -> jdbc.queryForList(
                "SELECT user_id FROM trainer_pt_participants WHERE user_id = :userId FOR UPDATE", params, String.class));
        });
    }

    /** 참가자 잠금 없이 이 행만 잠그는 다른 모듈도 기다린다. 끝났는지는 이 잠금을 얻은 뒤의 시각으로 판단해야 한다. */
    Optional<Appointment> lockAppointment(String linkId, String id) {
        return PtSessionLocks.acquire(() -> jdbc.query(SELECT + " AND appointment_id = :id FOR UPDATE",
            new MapSqlParameterSource("linkId", linkId).addValue("id", id), (rs, row) -> read(rs))).stream().findFirst();
    }

    // ---- 조회 ----

    List<Appointment> list(String linkId, LocalDate from, LocalDate to) {
        return jdbc.query(SELECT + " AND appointment_date BETWEEN :from AND :to"
                + " ORDER BY appointment_date, start_time, appointment_id",
            new MapSqlParameterSource("linkId", linkId).addValue("from", from).addValue("to", to),
            (rs, row) -> read(rs));
    }

    /** 두 사람 중 하나라도 겹치는 대기·확정 일정이 있는 연결. 끝난 연결도 나오므로 유효한지는 부르는 쪽이 확인한다. */
    List<String> overlappingLinkIds(String trainerId, String memberId, String exceptId, PtSlot slot) {
        return jdbc.queryForList("SELECT DISTINCT link_id FROM trainer_pt_appointments"
                + " WHERE appointment_date = :date AND start_time < :end AND end_time > :start"
                + " AND status IN ('PENDING', 'CONFIRMED') AND appointment_id <> :exceptId"
                + " AND (trainer_id IN (:trainerId, :memberId) OR member_id IN (:trainerId, :memberId))",
            slotParams(slot).addValue("exceptId", exceptId)
                .addValue("trainerId", trainerId).addValue("memberId", memberId), String.class);
    }

    // ---- 쓰기 ----

    void insert(Appointment created, String trainerId, String memberId) {
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                + " appointment_date, start_time, end_time, status, version, created_at, updated_at) VALUES (:id, :linkId,"
                + " :trainerId, :memberId, :date, :start, :end, :status, :version, :now, :now)",
            params(created).addValue("trainerId", trainerId).addValue("memberId", memberId));
    }

    /** @return 저장된 버전이 바로 앞 버전일 때만 true */
    boolean update(Appointment changed) {
        return jdbc.update("UPDATE trainer_pt_appointments SET appointment_date = :date, start_time = :start,"
                + " end_time = :end, status = :status, version = :version, updated_at = :now"
                + " WHERE appointment_id = :id AND link_id = :linkId AND version = :version - 1",
            params(changed)) == 1;
    }

    private static MapSqlParameterSource params(Appointment appointment) {
        return slotParams(appointment.slot())
            .addValue("id", appointment.id())
            .addValue("linkId", appointment.linkId())
            .addValue("status", appointment.status().name())
            .addValue("version", appointment.version())
            .addValue("now", LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS));
    }

    private static MapSqlParameterSource slotParams(PtSlot slot) {
        return new MapSqlParameterSource("date", slot.date())
            .addValue("start", slot.start()).addValue("end", slot.end());
    }

    private static Appointment read(ResultSet rs) throws SQLException {
        return new Appointment(rs.getString("appointment_id"), rs.getString("link_id"),
            new PtSlot(rs.getObject("appointment_date", LocalDate.class), rs.getObject("start_time", LocalTime.class),
                rs.getObject("end_time", LocalTime.class)),
            Status.valueOf(rs.getString("status")), rs.getLong("version"));
    }
}
