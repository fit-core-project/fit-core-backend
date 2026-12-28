package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.ToIntFunction;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.coaching.CoachingAdherence.PlannedDay;
import com.fitcore.api.domain.trainer.coaching.CoachingAdherence.Workout;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.Adherence;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CheckInRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CheckInView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.WeeklyReport;

/** 회원 본인 전용 주간 리포트와 컨디션 체크인. 다른 사용자를 지정하는 입력이 없다. */
@Service
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CoachingReportService {
    static final int MAX_WEEKS = 12;
    static final int CHECK_IN_BACKFILL_DAYS = 7;
    private static final int CHECK_IN_LISTED_DAYS = 28;

    private final CoachingGate gate;
    private final CoachingAdherence adherence;
    private final NamedParameterJdbcTemplate jdbc;

    private record DayStat(LocalDate date, int sets, BigDecimal volumeKg) {
    }

    private record CheckIn(LocalDate date, int energy, int sleepQuality, int soreness) {
    }

    /** 이번 주를 포함한 최근 weeks 주를 오래된 순으로. 이번 주는 오늘까지만 센다. */
    @Transactional(readOnly = true)
    public List<WeeklyReport> weeklyReports(int weeks) {
        String userId = gate.requireOwner();
        if (weeks < 1 || weeks > MAX_WEEKS) {
            throw CoachingGate.error(HttpStatus.BAD_REQUEST);
        }
        LocalDate today = CoachingTime.today();
        LocalDate thisMonday = CoachingTime.monday(today);
        LocalDate from = thisMonday.minusWeeks(weeks - 1L);
        MapSqlParameterSource range = new MapSqlParameterSource()
            .addValue("userId", userId).addValue("from", from).addValue("to", today);

        List<DayStat> stats = jdbc.query("SELECT s.workout_date AS done_on, COUNT(*) AS set_count,"
                + " SUM(CASE WHEN ws.tracking_mode = 'weightReps' AND ws.weight_kg > 0 THEN ws.weight_kg * ws.reps END)"
                + " AS volume_kg" + CoachingAdherence.VALID_SETS + " GROUP BY s.workout_date", range,
            (rs, i) -> new DayStat(rs.getObject("done_on", LocalDate.class), rs.getInt("set_count"),
                rs.getBigDecimal("volume_kg")));
        List<CheckIn> checkIns = checkIns(range);
        List<PlannedDay> planned = plannedDays(userId, from, thisMonday.plusDays(6));
        Set<Workout> workouts = planned.isEmpty() ? Set.of() : adherence.workouts(userId, from, today);

        List<WeeklyReport> reports = new ArrayList<>();
        for (LocalDate monday = from; !monday.isAfter(thisMonday); monday = monday.plusWeeks(1)) {
            LocalDate start = monday;
            LocalDate end = monday.plusDays(6);
            List<DayStat> days = stats.stream().filter(day -> within(day.date(), start, end)).toList();
            List<CheckIn> checks = checkIns.stream().filter(check -> within(check.date(), start, end)).toList();
            List<PlannedDay> plan = planned.stream().filter(day -> within(day.date(), start, end)).toList();
            Adherence result = CoachingAdherence.of(plan, workouts, today);
            reports.add(new WeeklyReport(start.toString(), end.toString(), start.equals(thisMonday),
                days.size(), days.stream().mapToInt(DayStat::sets).sum(),
                days.stream().map(DayStat::volumeKg).filter(Objects::nonNull).reduce(BigDecimal::add).orElse(null),
                plan.size(), result.dueDays(), result.doneDays(), result.rate(),
                checks.size(), average(checks, CheckIn::energy), average(checks, CheckIn::sleepQuality),
                average(checks, CheckIn::soreness)));
        }
        return reports;
    }

    @Transactional(readOnly = true)
    public List<CheckInView> checkIns() {
        String userId = gate.requireOwner();
        LocalDate today = CoachingTime.today();
        return checkIns(new MapSqlParameterSource().addValue("userId", userId)
                .addValue("from", today.minusDays(CHECK_IN_LISTED_DAYS - 1L)).addValue("to", today))
            .stream().map(CoachingReportService::view).toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CheckInView saveCheckIn(LocalDate date, CheckInRequest request) {
        String userId = gate.requireOwner();
        LocalDate today = CoachingTime.today();
        if (date.isAfter(today) || date.isBefore(today.minusDays(CHECK_IN_BACKFILL_DAYS))) {
            throw CoachingGate.error(HttpStatus.BAD_REQUEST);
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("userId", userId)
            .addValue("date", date)
            .addValue("energy", request.energy())
            .addValue("sleepQuality", request.sleepQuality())
            .addValue("soreness", request.soreness())
            .addValue("now", CoachingTime.nowUtc());
        String update = "UPDATE trainer_coaching_checkins SET energy = :energy, sleep_quality = :sleepQuality,"
            + " soreness = :soreness, updated_at = :now WHERE user_id = :userId AND check_date = :date";
        if (jdbc.update(update, params) == 0) {
            try {
                jdbc.update("INSERT INTO trainer_coaching_checkins (user_id, check_date, energy, sleep_quality, soreness,"
                    + " updated_at) VALUES (:userId, :date, :energy, :sleepQuality, :soreness, :now)", params);
            } catch (DuplicateKeyException e) {
                jdbc.update(update, params);
            }
        }
        return new CheckInView(date.toString(), request.energy(), request.sleepQuality(), request.soreness());
    }

    /** date 가 null 이면 본인 체크인을 모두 지운다. 이미 없어도 성공이다. */
    @Transactional
    public void deleteCheckIns(LocalDate date) {
        String userId = gate.requireOwner();
        jdbc.update("DELETE FROM trainer_coaching_checkins WHERE user_id = :userId"
                + (date == null ? "" : " AND check_date = :date"),
            new MapSqlParameterSource().addValue("userId", userId).addValue("date", date));
    }

    private List<CheckIn> checkIns(MapSqlParameterSource range) {
        return jdbc.query("SELECT check_date, energy, sleep_quality, soreness FROM trainer_coaching_checkins"
                + " WHERE user_id = :userId AND check_date BETWEEN :from AND :to ORDER BY check_date DESC", range,
            (rs, i) -> new CheckIn(rs.getObject("check_date", LocalDate.class), rs.getInt("energy"),
                rs.getInt("sleep_quality"), rs.getInt("soreness")));
    }

    /** 살아 있는 연결의 일정만 쓴다. 연결을 끊으면 리포트에서도 바로 빠진다. */
    private List<PlannedDay> plannedDays(String userId, LocalDate from, LocalDate to) {
        List<String> linkIds = gate.activeLinkIds(userId);
        if (linkIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT s.routine_final_id, s.accepted_at, s.closed_at, d.planned_date"
                    + " FROM trainer_coaching_schedules s JOIN trainer_coaching_schedule_days d"
                    + " ON d.schedule_id = s.schedule_id WHERE s.member_id = :userId AND s.link_id IN (:linkIds)"
                    + " AND s.accepted_at IS NOT NULL AND d.planned_date BETWEEN :from AND :to",
                new MapSqlParameterSource().addValue("userId", userId).addValue("linkIds", linkIds)
                    .addValue("from", from).addValue("to", to),
                (rs, i) -> new PlannedDay(rs.getString("routine_final_id"), rs.getObject("planned_date", LocalDate.class),
                    rs.getObject("accepted_at", LocalDateTime.class), rs.getObject("closed_at", LocalDateTime.class)))
            .stream().filter(PlannedDay::counts).toList();
    }

    private static boolean within(LocalDate date, LocalDate start, LocalDate end) {
        return !date.isBefore(start) && !date.isAfter(end);
    }

    private static Double average(List<CheckIn> checks, ToIntFunction<CheckIn> field) {
        return checks.isEmpty() ? null : checks.stream().mapToInt(field).average().orElseThrow();
    }

    private static CheckInView view(CheckIn check) {
        return new CheckInView(check.date().toString(), check.energy(), check.sleepQuality(), check.soreness());
    }
}
