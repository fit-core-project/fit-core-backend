package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.coaching.CoachingDtos.Adherence;

/** 수행률 계산. 운동 기록에서 나온 값이므로 회원 본인 응답에만 쓴다. */
@Component
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CoachingAdherence {
    /** 유효 세트가 하나 이상 있는 운동만 완료로 본다. 출석 집계와 같은 기준. */
    static final String VALID_SETS = " FROM workout_sessions s JOIN workout_sets ws"
        + " ON ws.workout_session_id = s.workout_session_id"
        + " WHERE s.user_id = :userId AND s.workout_date BETWEEN :from AND :to AND ws.set_index >= 1 AND ws.reps > 0";

    private final NamedParameterJdbcTemplate jdbc;

    record Workout(String copyId, LocalDate date) {
    }

    record PlannedDay(String copyId, LocalDate date, LocalDateTime acceptedAt, LocalDateTime closedAt) {
        /** 수락한 날부터 종료된 날 전까지만 계획으로 인정한다. */
        boolean counts() {
            return acceptedAt != null && !date.isBefore(CoachingTime.kstDate(acceptedAt))
                && (closedAt == null || date.isBefore(CoachingTime.kstDate(closedAt)));
        }
    }

    Set<Workout> workouts(String userId, LocalDate from, LocalDate to) {
        return new HashSet<>(jdbc.query("SELECT DISTINCT s.source_routine_final_id AS copy_id, s.workout_date AS done_on"
                + VALID_SETS + " AND s.source_routine_final_id IS NOT NULL",
            new MapSqlParameterSource().addValue("userId", userId).addValue("from", from).addValue("to", to),
            (rs, i) -> new Workout(rs.getString("copy_id"), rs.getObject("done_on", LocalDate.class))));
    }

    /** 오늘은 아직 끝나지 않았으므로 완료했을 때만 분모에 넣는다. */
    static Adherence of(List<PlannedDay> days, Set<Workout> workouts, LocalDate today) {
        int due = 0;
        int done = 0;
        for (PlannedDay day : days) {
            if (!day.counts() || day.date().isAfter(today)) {
                continue;
            }
            boolean completed = workouts.contains(new Workout(day.copyId(), day.date()));
            if (completed) {
                done++;
            }
            if (completed || day.date().isBefore(today)) {
                due++;
            }
        }
        return new Adherence(due, done, due == 0 ? null : (double) done / due);
    }
}
