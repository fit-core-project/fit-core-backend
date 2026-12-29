package com.fitcore.api.domain.trainer.care;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.care.CareContract.CarePt;
import com.fitcore.api.domain.trainer.care.CareContract.CareSlot;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;

/**
 * 연결마다의 PT 횟수와 예약. 연결이 유효하면 트레이너와 회원이 함께 보는 정보라 기록 공유 동의와는 관계없다.
 *
 * <p>테이블은 기능이 꺼져도 있으므로 같은 플래그로 켜지는 빈이 있을 때만 읽는다. V15, V24, V25 는 콜레이션이 다를 수 있어 SQL 로
 * 조인하지 않는다.
 */
@Component
@RequiredArgsConstructor
class CareLessons {
    private static final CarePt OFF = new CarePt(null, null, null, null, 0, List.of());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private final CareQueries queries;
    private final ObjectProvider<PtAppointmentService> calendar;
    private final ObjectProvider<PtSessionService> sessions;

    private record Slot(String id, String linkId, LocalDateTime start, LocalDateTime end, boolean confirmed) {
        /** 시작 시각이 지난 제안은 확정될 수 없으므로 대기 중이 아니다. */
        boolean upcoming(LocalDateTime now) {
            return start.isAfter(now);
        }

        CareSlot view() {
            return new CareSlot(start.toLocalDate().toString(), TIME.format(start), TIME.format(end),
                confirmed ? "CONFIRMED" : "PENDING");
        }
    }

    /** remaining 은 유효한 등록이 없으면 null. */
    private record Balance(String linkId, Long remaining, long completed) {
    }

    /** @param now KST */
    Map<String, CarePt> read(CareScope scope, LocalDateTime now) {
        if (calendar.getIfAvailable() == null) {
            return scope.linkIds().stream().collect(Collectors.toMap(link -> link, link -> OFF));
        }
        Map<String, List<Slot>> slots = slots(scope, now.toLocalDate());
        boolean counted = sessions.getIfAvailable() != null;
        Map<String, Balance> balances = counted ? balances(scope) : Map.of();
        Map<String, CarePt> lessons = new HashMap<>();
        for (String linkId : scope.linkIds()) {
            Balance balance = balances.getOrDefault(linkId, new Balance(linkId, null, 0));
            lessons.put(linkId, view(slots.getOrDefault(linkId, List.of()), counted ? balance : null, now));
        }
        return lessons;
    }

    private static CarePt view(List<Slot> slots, Balance balance, LocalDateTime now) {
        List<Slot> upcoming = slots.stream().filter(slot -> slot.upcoming(now)).toList();
        List<Slot> pending = upcoming.stream().filter(slot -> !slot.confirmed()).toList();
        return new CarePt(balance == null ? null : balance.remaining(), balance == null ? null : balance.completed(),
            upcoming.stream().filter(Slot::confirmed).findFirst().map(Slot::view).orElse(null),
            pending.stream().findFirst().map(Slot::view).orElse(null), pending.size(),
            slots.stream().filter(slot -> slot.start().toLocalDate().equals(now.toLocalDate()))
                .filter(slot -> slot.confirmed() || slot.upcoming(now)).map(Slot::view).toList());
    }

    /** 오늘부터의 확정과 대기, 이른 시각부터. */
    private Map<String, List<Slot>> slots(CareScope scope, LocalDate today) {
        return queries.in(scope.linkIds(), "SELECT appointment_id, link_id, member_id, appointment_date, start_time,"
                + " end_time, status FROM trainer_pt_appointments WHERE link_id IN (:ids) AND trainer_id = :trainerId"
                + " AND appointment_date >= :today AND status IN ('PENDING', 'CONFIRMED')",
            Map.of("trainerId", scope.trainerId(), "today", today),
            (rs, row) -> {
                String linkId = rs.getString("link_id");
                if (!scope.owns(linkId, rs.getString("member_id"))) return null;
                LocalDate date = rs.getObject("appointment_date", LocalDate.class);
                return new Slot(rs.getString("appointment_id"), linkId,
                    date.atTime(rs.getObject("start_time", LocalTime.class)),
                    date.atTime(rs.getObject("end_time", LocalTime.class)), "CONFIRMED".equals(rs.getString("status")));
            }).stream().sorted(Comparator.comparing(Slot::start).thenComparing(Slot::id))
            .collect(Collectors.groupingBy(Slot::linkId));
    }

    /** PtSessionLedger 와 같은 계산이다. 정정한 등록과 수업은 빼고 센다. */
    private Map<String, Balance> balances(CareScope scope) {
        return queries.in(scope.linkIds(), "SELECT e.link_id, e.member_id,"
                + " SUM(CASE WHEN e.kind = 'GRANT' THEN 1 ELSE 0 END) AS grant_count,"
                + " SUM(CASE WHEN e.kind = 'GRANT' THEN e.quantity ELSE 0 END) AS registered_total,"
                + " SUM(CASE WHEN e.kind = 'COMPLETED' THEN 1 ELSE 0 END) AS completed_count,"
                + " SUM(CASE WHEN e.kind = 'COMPLETED' THEN e.deducted ELSE 0 END) AS deducted_total"
                + " FROM trainer_pt_session_events e WHERE e.link_id IN (:ids) AND e.trainer_id = :trainerId"
                + " AND e.kind IN ('GRANT', 'COMPLETED') AND NOT EXISTS"
                + " (SELECT 1 FROM trainer_pt_session_events r WHERE r.reverses_id = e.event_id)"
                + " GROUP BY e.link_id, e.member_id",
            Map.of("trainerId", scope.trainerId()),
            (rs, row) -> {
                String linkId = rs.getString("link_id");
                if (!scope.owns(linkId, rs.getString("member_id"))) return null;
                return new Balance(linkId, rs.getLong("grant_count") == 0 ? null
                    : (Long) (rs.getLong("registered_total") - rs.getLong("deducted_total")), rs.getLong("completed_count"));
            }).stream().collect(Collectors.toMap(Balance::linkId, balance -> balance));
    }
}
