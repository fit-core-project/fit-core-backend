package com.fitcore.api.domain.weight.feedback;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 중량 추천과 그 결과. 추천을 받은 본인만 결과를 남길 수 있고, 추천 하나에 결과는 하나다. */
@Service
@RequiredArgsConstructor
public class WeightFeedbackService {
    private static final int RECENT_LIMIT = 100;

    private static final String SELECT_FEEDBACK =
        "SELECT r.recommendation_id, r.exercise_id, r.weight_kg, f.decision, f.actual_weight_kg, f.actual_reps,"
            + " f.actual_rir, f.failed, f.form_issue, f.pain, f.reason, f.set_type, f.rest_seconds, f.stop_reason,"
            + " f.recorded_at FROM weight_feedback f"
            + " JOIN weight_recommendations r ON r.recommendation_id = f.recommendation_id";

    private final NamedParameterJdbcTemplate jdbc;
    private final SecurityUtils securityUtils;

    /**
     * 추천을 보여 주기 직전에 추천 오케스트레이터만 부른다. 추천은 지금 로그인한 사용자의 것으로 저장한다.
     * 최근 기록(recent)과 근거(reasons)는 저장하지 않고, 넘겨받은 recommendationId 는 쓰지 않는다.
     *
     * @param recommendation 추천 응답의 필드와 equipmentId, setIndex, minReps, maxReps. exerciseId 와 version 은 필수다.
     *     sleepHours, readiness 는 회원이 이 요청에 직접 적었을 때만 넣는다. 본인의 다음 추천에만 쓰고 결과나 분석으로 내보내지 않는다.
     * @return 새로 만든 추천 ID. 응답의 recommendationId 로 내려줘야 결과를 받을 수 있다.
     */
    @Transactional
    public String record(Map<String, Object> recommendation) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO weight_recommendations (recommendation_id, user_id, exercise_id, equipment_id,"
                + " set_index, weight_kg, min_reps, max_reps, confidence, exploration, blocked, engine_version,"
                + " created_at, sleep_hours, readiness) VALUES (:id, :userId, :exerciseId, :equipmentId, :setIndex,"
                + " :weightKg, :minReps, :maxReps, :confidence, :exploration, :blocked, :version, :now, :sleepHours,"
                + " :readiness)",
            new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("userId", securityUtils.getCurrentUserId())
                .addValue("exerciseId", text(recommendation, "exerciseId"))
                .addValue("equipmentId", text(recommendation, "equipmentId"))
                .addValue("setIndex", integer(recommendation, "setIndex"))
                .addValue("weightKg", scaled(decimal(recommendation, "weightKg"), 2))
                .addValue("minReps", integer(recommendation, "minReps"))
                .addValue("maxReps", integer(recommendation, "maxReps"))
                .addValue("confidence", text(recommendation, "confidence"))
                .addValue("exploration", Boolean.TRUE.equals(recommendation.get("exploration")))
                .addValue("blocked", Boolean.TRUE.equals(recommendation.get("blocked")))
                .addValue("version", text(recommendation, "version"))
                .addValue("sleepHours", scaled(decimal(recommendation, "sleepHours"), 2))
                .addValue("readiness", text(recommendation, "readiness"))
                .addValue("now", utcNow()));
        return id;
    }

    /**
     * 처음에는 결정만, 나중에 실제 값을 보내도 된다. 보내지 않은 값은 이미 기록한 값을 유지하므로, 같은 요청이 반복되거나 늦게
     * 다시 도착해도 실제 값이 지워지지 않는다. 빈 문자열은 사유를 지운다.
     *
     * <p>추천 행을 먼저 잠가 같은 추천의 요청을 한 줄로 세운다. 없는 추천과 다른 사용자의 추천은 같은 404 다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> submit(WeightFeedbackRequest request) {
        LocalDateTime now = utcNow();
        LocalDateTime dayStart = now.plusHours(9).toLocalDate().atStartOfDay().minusHours(9);
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", request.recommendationId())
            .addValue("userId", securityUtils.getCurrentUserId())
            .addValue("decision", request.decision())
            .addValue("actualWeightKg", scaled(request.actualWeightKg(), 2))
            .addValue("actualReps", request.actualReps())
            .addValue("actualRir", scaled(request.actualRir(), 1))
            .addValue("failed", request.failed())
            .addValue("formIssue", request.formIssue())
            .addValue("pain", request.pain())
            .addValue("reason", stripped(request.reason()))
            .addValue("setType", request.setType())
            .addValue("restSeconds", request.restSeconds())
            .addValue("stopReason", stripped(request.stopReason()))
            .addValue("dayStart", dayStart).addValue("now", now);
        if (jdbc.queryForList("SELECT recommendation_id FROM weight_recommendations"
            + " WHERE recommendation_id = :id AND user_id = :userId FOR UPDATE", params, String.class).isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        int updated = jdbc.update("UPDATE weight_feedback SET decision = :decision,"
            // 다른 날에 수락만 한 경우 첫 실적 날짜를 사용하고 재전송이나 수정으로는 옮기지 않는다.
            + " recorded_at = CASE WHEN recorded_at < :dayStart AND actual_weight_kg IS NULL AND actual_reps IS NULL"
            + " AND actual_rir IS NULL AND failed IS NULL AND pain IS NULL AND form_issue IS NULL"
            + " AND (:actualWeightKg IS NOT NULL OR :actualReps IS NOT NULL OR :actualRir IS NOT NULL"
            + " OR :failed IS NOT NULL OR :pain IS NOT NULL OR :formIssue IS NOT NULL)"
            + " THEN :now ELSE recorded_at END,"
            + " actual_weight_kg = COALESCE(:actualWeightKg, actual_weight_kg),"
            + " actual_reps = COALESCE(:actualReps, actual_reps), actual_rir = COALESCE(:actualRir, actual_rir),"
            + " failed = COALESCE(:failed, failed), form_issue = COALESCE(:formIssue, form_issue),"
            + " pain = COALESCE(:pain, pain), reason = COALESCE(:reason, reason),"
            + " set_type = COALESCE(:setType, set_type), rest_seconds = COALESCE(:restSeconds, rest_seconds),"
            + " stop_reason = COALESCE(:stopReason, stop_reason) WHERE recommendation_id = :id", params);
        if (updated == 0) {
            jdbc.update("INSERT INTO weight_feedback (recommendation_id, decision, actual_weight_kg, actual_reps,"
                + " actual_rir, failed, form_issue, pain, reason, set_type, rest_seconds, stop_reason, recorded_at)"
                + " VALUES (:id, :decision, :actualWeightKg, :actualReps, :actualRir, :failed, :formIssue, :pain,"
                + " :reason, :setType, :restSeconds, :stopReason, :now)", params);
        }
        return jdbc.query(SELECT_FEEDBACK + " WHERE r.recommendation_id = :id", params,
            (rs, row) -> feedback(rs)).getFirst();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> mine() {
        return recent(securityUtils.getCurrentUserId());
    }

    /**
     * 회원의 최근 결과. GET /api/weight/feedback 의 항목과 같은 모양이다.
     *
     * <p>권한을 확인하지 않는다. 요청마다 trainer.WeightPrescriptionService.requireTrainerRead(memberId) 를 통과한 바로 다음에만
     * 불러야 한다.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> forMember(String memberId) {
        return recent(memberId);
    }

    private List<Map<String, Object>> recent(String userId) {
        return jdbc.query(SELECT_FEEDBACK + " WHERE r.user_id = :userId"
                + " ORDER BY f.recorded_at DESC, f.recommendation_id LIMIT " + RECENT_LIMIT,
            new MapSqlParameterSource("userId", userId), (rs, row) -> feedback(rs));
    }

    private static Map<String, Object> feedback(ResultSet rs) throws SQLException {
        Map<String, Object> feedback = new LinkedHashMap<>();
        feedback.put("recommendationId", rs.getString("recommendation_id"));
        feedback.put("exerciseId", rs.getString("exercise_id"));
        feedback.put("recommendedWeightKg", rs.getBigDecimal("weight_kg"));
        feedback.put("decision", rs.getString("decision"));
        feedback.put("actualWeightKg", rs.getBigDecimal("actual_weight_kg"));
        feedback.put("actualReps", rs.getObject("actual_reps", Integer.class));
        feedback.put("actualRir", rs.getBigDecimal("actual_rir"));
        feedback.put("failed", flag(rs, "failed"));
        feedback.put("formIssue", flag(rs, "form_issue"));
        feedback.put("pain", flag(rs, "pain"));
        feedback.put("reason", nonEmpty(rs.getString("reason")));
        feedback.put("setType", rs.getString("set_type"));
        feedback.put("restSeconds", rs.getObject("rest_seconds", Integer.class));
        feedback.put("stopReason", nonEmpty(rs.getString("stop_reason")));
        feedback.put("recordedAt",
            rs.getObject("recorded_at", LocalDateTime.class).toInstant(ZoneOffset.UTC).toString());
        return feedback;
    }

    /** 기록하지 않은 값과 false 를 구분한다. */
    private static Boolean flag(ResultSet rs, String column) throws SQLException {
        boolean value = rs.getBoolean(column);
        return rs.wasNull() ? null : value;
    }

    private static String nonEmpty(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String stripped(String value) {
        return value == null ? null : value.strip();
    }

    private static String text(Map<String, Object> from, String key) {
        Object value = from.get(key);
        return value == null ? null : value.toString();
    }

    private static BigDecimal decimal(Map<String, Object> from, String key) {
        String value = text(from, key);
        return value == null ? null : new BigDecimal(value);
    }

    private static Integer integer(Map<String, Object> from, String key) {
        BigDecimal value = decimal(from, key);
        return value == null ? null : value.intValueExact();
    }

    private static BigDecimal scaled(BigDecimal value, int scale) {
        return value == null ? null : value.setScale(scale, RoundingMode.HALF_UP);
    }

    static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }
}
