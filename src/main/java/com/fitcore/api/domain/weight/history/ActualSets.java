package com.fitcore.api.domain.weight.history;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 추천 결과(V32)와 추천할 때의 컨디션(V33)을 읽는다. 언제나 부른 사람이 넘긴 로그인 사용자 한 명의 행만 읽는다.
 * 분석 동의(weight_analytics_consents)와는 관계없다. 본인의 기록을 본인의 추천에만 쓴다.
 */
@Component
@RequiredArgsConstructor
class ActualSets {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 한 해 동안의 실제 결과를 기록한 순서로 읽는다. 날짜는 결과를 처음 기록한 KST 날짜다. 추천한 날은 루틴을 만든 날이라
     * 운동한 날과 다를 수 있다.
     */
    List<ActualSet> of(String userId, String exerciseId, LocalDate today) {
        return jdbc.query("""
            SELECT r.equipment_id, f.recorded_at, f.set_type, f.actual_weight_kg, f.actual_reps, f.actual_rir,
                   f.failed, f.form_issue, f.pain, f.stop_reason, f.rest_seconds
            FROM weight_recommendations r
            JOIN weight_feedback f ON f.recommendation_id = r.recommendation_id
            WHERE r.user_id = :userId AND r.exercise_id = :exerciseId
              AND f.recorded_at >= :from AND f.recorded_at < :to
            ORDER BY f.recorded_at, r.set_index, r.recommendation_id
            """, days(userId, today.minusDays(HistoryFacts.DAYS_YEAR), today).addValue("exerciseId", exerciseId),
            (rs, row) -> ActualSet.of(kstDate(rs.getObject("recorded_at", LocalDateTime.class)),
                rs.getString("equipment_id"), rs.getString("set_type"), number(rs, "actual_weight_kg"),
                rs.getObject("actual_reps", Integer.class), number(rs, "actual_rir"), flag(rs, "failed"),
                flag(rs, "form_issue"), flag(rs, "pain"), rs.getString("stop_reason"),
                rs.getObject("rest_seconds", Integer.class)));
    }

    /**
     * 오늘 앞선 추천에 직접 적은 수면 시간과 컨디션 중 가장 나중 값. 적은 것만 넣는다. 다른 날의 값은 오늘에 대해 말해 주는 것이
     * 없고, 그날의 실패를 봐주는 근거로도 쓰지 않으므로 읽지 않는다.
     */
    Map<String, Object> reported(String userId, LocalDate today) {
        Map<String, Object> reported = new LinkedHashMap<>();
        jdbc.query("""
            SELECT sleep_hours, readiness FROM weight_recommendations
            WHERE user_id = :userId AND created_at >= :from AND created_at < :to
              AND (sleep_hours IS NOT NULL OR readiness IS NOT NULL)
            ORDER BY created_at DESC, recommendation_id
            """, days(userId, today, today), rs -> {
                Double sleep = number(rs, "sleep_hours");
                String readiness = rs.getString("readiness");
                if (sleep != null) {
                    reported.putIfAbsent("sleepHours", sleep);
                }
                if (readiness != null) {
                    reported.putIfAbsent("readiness", readiness);
                }
            });
        return reported;
    }

    private static MapSqlParameterSource days(String userId, LocalDate first, LocalDate last) {
        return new MapSqlParameterSource("userId", userId).addValue("from", utcStart(first))
            .addValue("to", utcStart(last.plusDays(1)));
    }

    private static LocalDateTime utcStart(LocalDate kstDate) {
        return kstDate.atStartOfDay(KST).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static LocalDate kstDate(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(KST).toLocalDate();
    }

    private static Double number(ResultSet rs, String column) throws SQLException {
        BigDecimal value = rs.getBigDecimal(column);
        return value == null ? null : value.doubleValue();
    }

    /** 적지 않은 값과 false 를 구분한다. */
    private static Boolean flag(ResultSet rs, String column) throws SQLException {
        boolean value = rs.getBoolean(column);
        return rs.wasNull() ? null : value;
    }
}
