package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.trainer.coaching.CoachingAdherence.PlannedDay;
import com.fitcore.api.domain.trainer.coaching.CoachingAdherence.Workout;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CopyView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.DecisionRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleAction;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleBoard;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleView;
import com.fitcore.api.domain.trainer.coaching.CoachingGate.Party;
import com.fitcore.api.domain.trainer.coaching.CoachingGate.Role;

/** 회원이 수락한 루틴 복제본에 대한 일정 제안. 회원이 수락하기 전에는 아무것도 바뀌지 않는다. */
@Service
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CoachingScheduleService {
    static final int MAX_DAYS_AHEAD = 56;
    static final int MAX_PROPOSALS_PER_DAY = 20;
    private static final int MAX_LISTED = 40;
    private static final String ROWS = "SELECT schedule_id, routine_final_id, status, created_at, accepted_at, closed_at"
        + " FROM trainer_coaching_schedules WHERE link_id = :linkId";

    private final CoachingGate gate;
    private final CoachingNoticeService notices;
    private final CoachingAdherence adherence;
    private final ObjectProvider<AcceptedCopies> acceptedCopies;
    private final RoutineFinalRepository routineFinals;
    private final NamedParameterJdbcTemplate jdbc;

    @Transactional(readOnly = true)
    public ScheduleBoard board(String linkId) {
        Party party = gate.requireParty(linkId);
        List<CopyView> copies = copies(party);
        Set<String> copyIds = copies.stream().map(CopyView::copyId).collect(Collectors.toSet());
        // 진행 중인 제안과 수락본이 지난 이력에 밀려 빠지지 않게 먼저 정렬한다.
        List<Row> rows = jdbc.query(ROWS + " ORDER BY CASE WHEN active_slot IS NULL THEN 1 ELSE 0 END,"
                    + " created_at DESC, schedule_id LIMIT " + MAX_LISTED,
                new MapSqlParameterSource("linkId", linkId), (rs, i) -> read(rs))
            .stream().filter(row -> copyIds.contains(row.copyId())).toList();
        return new ScheduleBoard(acceptedCopies.getIfAvailable() != null, copies, views(party, rows));
    }

    // READ_COMMITTED: 동시 중복 요청에서 진 쪽이 먼저 커밋된 제안과 날짜를 읽을 수 있어야 한다.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ScheduleView propose(String linkId, ScheduleRequest request) {
        Party party = gate.requireRole(linkId, Role.TRAINER);
        String copyId = requireCopy(party, request.copyId().toLowerCase(Locale.ROOT));
        List<LocalDate> dates = request.plannedDates().stream().distinct().sorted().toList();
        LocalDateTime now = CoachingTime.nowUtc();
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("linkId", linkId)
            .addValue("memberId", party.memberId())
            .addValue("trainerId", party.trainerId())
            .addValue("copyId", copyId)
            .addValue("requestId", request.requestId().toLowerCase(Locale.ROOT))
            .addValue("slot", slot(linkId, copyId, 'P'))
            .addValue("now", now)
            .addValue("since", now.minusDays(1));

        Optional<Row> previous = findByRequest(params);
        if (previous.isPresent()) {
            return replay(party, previous.get(), copyId, dates);
        }
        LocalDate today = CoachingTime.today();
        if (dates.getFirst().isBefore(today) || dates.getLast().isAfter(today.plusDays(MAX_DAYS_AHEAD))) {
            throw CoachingGate.error(HttpStatus.BAD_REQUEST);
        }
        Integer recent = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coaching_schedules"
            + " WHERE link_id = :linkId AND created_at > :since", params, Integer.class);
        if (recent != null && recent >= MAX_PROPOSALS_PER_DAY) {
            throw CoachingGate.error(HttpStatus.TOO_MANY_REQUESTS);
        }

        String scheduleId = UUID.randomUUID().toString();
        try {
            jdbc.update("INSERT INTO trainer_coaching_schedules (schedule_id, link_id, member_id, trainer_id,"
                + " routine_final_id, request_id, status, active_slot, created_at) VALUES (:scheduleId, :linkId,"
                + " :memberId, :trainerId, :copyId, :requestId, 'PROPOSED', :slot, :now)",
                params.addValue("scheduleId", scheduleId));
        } catch (DuplicateKeyException e) {
            // 같은 요청이 동시에 저장됐거나, 이 복제본에 대기 중인 제안이 이미 있다.
            Row winner = findByRequest(params).orElseThrow(() -> CoachingGate.error(HttpStatus.CONFLICT));
            return replay(party, winner, copyId, dates);
        }
        jdbc.batchUpdate("INSERT INTO trainer_coaching_schedule_days (schedule_id, planned_date)"
            + " VALUES (:scheduleId, :plannedDate)", dates.stream()
            .map(date -> new MapSqlParameterSource().addValue("scheduleId", scheduleId).addValue("plannedDate", date))
            .toArray(MapSqlParameterSource[]::new));
        notices.add(party.memberId(), linkId, "SCHEDULE_PROPOSED", scheduleId);
        return view(party, new Row(scheduleId, copyId, "PROPOSED", now, null, null));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ScheduleView decide(String linkId, String scheduleId, DecisionRequest request) {
        ScheduleAction action = request.action();
        Party party = gate.requireRole(linkId, action.role);
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("linkId", linkId)
            .addValue("scheduleId", scheduleId)
            .addValue("now", CoachingTime.nowUtc());
        Row row = lock(params);
        requireCopy(party, row.copyId());
        if (row.status().equals(action.result)) {
            return view(party, row);
        }
        if (!row.status().equals(action.from)) {
            throw CoachingGate.error(HttpStatus.CONFLICT);
        }

        params.addValue("copyId", row.copyId()).addValue("result", action.result);
        if (action == ScheduleAction.ACCEPT) {
            LocalDate last = jdbc.queryForObject("SELECT MAX(planned_date) FROM trainer_coaching_schedule_days"
                + " WHERE schedule_id = :scheduleId", params, LocalDate.class);
            if (last == null || last.isBefore(CoachingTime.today())) {
                throw CoachingGate.error(HttpStatus.CONFLICT);
            }
            jdbc.update("UPDATE trainer_coaching_schedules SET status = 'SUPERSEDED', active_slot = NULL,"
                + " closed_at = :now WHERE link_id = :linkId AND routine_final_id = :copyId AND status = 'ACCEPTED'", params);
            jdbc.update("UPDATE trainer_coaching_schedules SET status = :result, active_slot = :slot, accepted_at = :now"
                + " WHERE schedule_id = :scheduleId", params.addValue("slot", slot(linkId, row.copyId(), 'A')));
        } else {
            jdbc.update("UPDATE trainer_coaching_schedules SET status = :result, active_slot = NULL, closed_at = :now"
                + " WHERE schedule_id = :scheduleId", params);
        }
        notices.add(party.otherId(), linkId, "SCHEDULE_" + action.result, scheduleId);
        return view(party, lock(params));
    }

    private ScheduleView replay(Party party, Row row, String copyId, List<LocalDate> dates) {
        ScheduleView view = view(party, row);
        if (!row.copyId().equals(copyId) || !view.plannedDates().equals(dates.stream().map(LocalDate::toString).toList())) {
            throw CoachingGate.error(HttpStatus.CONFLICT);
        }
        return view;
    }

    private String requireCopy(Party party, String copyId) {
        if (copies(party).stream().noneMatch(copy -> copy.copyId().equals(copyId))) {
            throw CoachingGate.error(HttpStatus.NOT_FOUND);
        }
        return copyId;
    }

    /** 제목은 보는 사람 본인 소유의 루틴에서만 읽는다. 트레이너에게는 회원이 바꿨을 수 있는 복제본 제목을 주지 않는다. */
    private List<CopyView> copies(Party party) {
        AcceptedCopies source = acceptedCopies.getIfAvailable();
        if (source == null) {
            return List.of();
        }
        List<AcceptedCopies.Copy> copies = source.forLink(party.linkId());
        Map<String, RoutineFinalEntity> finals = routineFinals.findAllById(copies.stream()
                .flatMap(copy -> Stream.of(copy.routineFinalId(), copy.sourceRoutineFinalId()))
                .filter(Objects::nonNull).distinct().toList())
            .stream().collect(Collectors.toMap(RoutineFinalEntity::getId, Function.identity()));
        List<CopyView> views = new ArrayList<>();
        for (AcceptedCopies.Copy copy : copies) {
            RoutineFinalEntity saved = finals.get(copy.routineFinalId());
            if (saved == null || !party.memberId().equals(saved.getUserId())) {
                continue;
            }
            RoutineFinalEntity titled = party.role() == Role.MEMBER ? saved : finals.get(copy.sourceRoutineFinalId());
            boolean ownTitle = titled != null && party.userId().equals(titled.getUserId())
                && titled.getFinalRoutinePayload() != null;
            views.add(new CopyView(saved.getId(), ownTitle ? titled.getFinalRoutinePayload().getSummaryTitle() : null));
        }
        return views;
    }

    private ScheduleView view(Party party, Row row) {
        return views(party, List.of(row)).getFirst();
    }

    private List<ScheduleView> views(Party party, List<Row> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<String, List<LocalDate>> dates = jdbc.query("SELECT schedule_id, planned_date FROM"
                    + " trainer_coaching_schedule_days WHERE schedule_id IN (:ids) ORDER BY planned_date",
                new MapSqlParameterSource("ids", rows.stream().map(Row::id).toList()),
                (rs, i) -> Map.entry(rs.getString("schedule_id"), rs.getObject("planned_date", LocalDate.class)))
            .stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        LocalDate today = CoachingTime.today();
        boolean owner = party.role() == Role.MEMBER;
        // 트레이너 응답에서는 운동 기록을 조회조차 하지 않는다.
        Set<Workout> workouts = !owner ? Set.of() : dates.values().stream().flatMap(List::stream)
            .min(LocalDate::compareTo).filter(first -> !first.isAfter(today))
            .map(first -> adherence.workouts(party.memberId(), first, today)).orElse(Set.of());
        return rows.stream().map(row -> {
            List<LocalDate> planned = dates.getOrDefault(row.id(), List.of());
            return new ScheduleView(row.id(), row.copyId(), row.status(),
                planned.stream().map(LocalDate::toString).toList(), CoachingTime.iso(row.createdAt()),
                owner && row.acceptedAt() != null
                    ? CoachingAdherence.of(planned.stream()
                        .map(date -> new PlannedDay(row.copyId(), date, row.acceptedAt(), row.closedAt())).toList(),
                        workouts, today)
                    : null);
        }).toList();
    }

    private Row lock(MapSqlParameterSource params) {
        return jdbc.query(ROWS + " AND schedule_id = :scheduleId FOR UPDATE", params, (rs, i) -> read(rs))
            .stream().findFirst().orElseThrow(() -> CoachingGate.error(HttpStatus.NOT_FOUND));
    }

    private Optional<Row> findByRequest(MapSqlParameterSource params) {
        return jdbc.query(ROWS + " AND request_id = :requestId", params, (rs, i) -> read(rs)).stream().findFirst();
    }

    private static String slot(String linkId, String copyId, char kind) {
        return linkId + ':' + copyId + ':' + kind;
    }

    private static Row read(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getString("schedule_id"), rs.getString("routine_final_id"), rs.getString("status"),
            rs.getObject("created_at", LocalDateTime.class), rs.getObject("accepted_at", LocalDateTime.class),
            rs.getObject("closed_at", LocalDateTime.class));
    }

    private record Row(
        String id, String copyId, String status, LocalDateTime createdAt, LocalDateTime acceptedAt, LocalDateTime closedAt
    ) {
    }
}
