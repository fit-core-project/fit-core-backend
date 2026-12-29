package com.fitcore.api.domain.weight.feedback;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.weight.feedback.WeightAnalytics.EquipmentError;

/**
 * 추천 결과 분석과 그 동의. 동의는 요청마다 확인하며, 동의하지 않아도 추천과 결과 기록은 그대로 쓸 수 있다.
 * 정지되거나 역할이 바뀌어 계정의 epoch 가 오르면 동의도 효력을 잃는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WeightAnalyticsService {
    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 주간 집계를 남기는 최소 인원. trainer.privacy 의 소수집단 기준과 같고, 설정으로 낮출 수 없게 상수로 둔다. */
    static final int MIN_COHORT = 10;

    /** 서버가 꺼져 있어 건너뛴 주도 다음 실행에서 채운다. */
    private static final int CATCH_UP_WEEKS = 4;

    private static final String RESULTS = " FROM weight_feedback f"
        + " JOIN weight_recommendations r ON r.recommendation_id = f.recommendation_id";

    /** 워밍업·드롭·보조·강제 세트는 추천의 정확도나 실패로 세지 않는다. */
    private static final String WORKING = "(f.set_type IS NULL OR f.set_type = 'WORKING')";

    /** 자세가 무너졌거나 통증이 있던 세트로도 정확도를 판단하지 않는다. */
    private static final String FAIR = WORKING + " AND COALESCE(f.form_issue, 0) = 0 AND COALESCE(f.pain, 0) = 0";

    /**
     * 추천 중량 그대로 든 세트만 과소·과대를 판단한다. 다른 중량의 결과로는 추측하지 않는다. 보조 중량처럼 클수록 쉬운
     * 단위도 있어 중량의 크기로 방향을 정할 수 없다.
     */
    private static final String AS_RECOMMENDED = FAIR
        + " AND COALESCE(f.actual_weight_kg, CASE WHEN f.decision = 'ACCEPTED' THEN r.weight_kg END) = r.weight_kg";

    private static final String MEAN_ERROR =
        "AVG(CASE WHEN " + FAIR + " THEN ABS(f.actual_weight_kg - r.weight_kg) END)";

    private static final String MEASURES = "COUNT(*) AS result_count,"
        + sum("f.decision = 'ACCEPTED'") + " AS adopted,"
        + sum("f.decision = 'MODIFIED'") + " AS modified,"
        + sum("f.decision = 'REJECTED'") + " AS rejected,"
        + sum(FAIR + " AND f.actual_reps BETWEEN r.min_reps AND r.max_reps") + " AS target_met,"
        + sum(AS_RECOMMENDED + " AND f.actual_reps > r.max_reps") + " AS too_light,"
        + sum(AS_RECOMMENDED + " AND f.actual_reps < r.min_reps") + " AS too_heavy,"
        + sum(WORKING + " AND f.failed = 1") + " AS failures,"
        + MEAN_ERROR + " AS mean_absolute_error_kg";

    private final NamedParameterJdbcTemplate jdbc;
    private final TrainerAccess access;

    @Transactional(readOnly = true)
    public boolean consented(String userId) {
        return jdbc.queryForList("SELECT access_epoch FROM weight_analytics_consents"
                + " WHERE user_id = :userId AND enabled = 1", new MapSqlParameterSource("userId", userId), Long.class)
            .stream().anyMatch(epoch -> access.sameEpoch(userId, epoch));
    }

    /**
     * 이미 같은 상태면 시작 시각을 바꾸지 않는다. MariaDB 는 대입을 왼쪽부터 차례로 하므로 비교에 쓰는 컬럼보다
     * changed_at 을 먼저 정해야 한다.
     */
    @Transactional
    public boolean changeConsent(String userId, boolean enabled) {
        jdbc.update("INSERT INTO weight_analytics_consents (user_id, enabled, access_epoch, changed_at)"
                + " VALUES (:userId, :enabled, :epoch, :now) ON DUPLICATE KEY UPDATE"
                + " changed_at = CASE WHEN enabled = VALUES(enabled) AND access_epoch = VALUES(access_epoch)"
                + " THEN changed_at ELSE VALUES(changed_at) END,"
                + " enabled = VALUES(enabled), access_epoch = VALUES(access_epoch)",
            new MapSqlParameterSource("userId", userId).addValue("enabled", enabled)
                .addValue("epoch", access.epoch(userId)).addValue("now", WeightFeedbackService.utcNow()));
        return consented(userId);
    }

    /** 본인의 모든 결과를 그때그때 계산한다. 동의하지 않았으면 계산하지 않고 0 을 돌려준다. */
    @Transactional(readOnly = true)
    public WeightAnalytics summary(String userId) {
        if (!consented(userId)) {
            return WeightAnalytics.EMPTY;
        }
        MapSqlParameterSource user = new MapSqlParameterSource("userId", userId);
        List<EquipmentError> byEquipment = jdbc.query("SELECT r.equipment_id, COUNT(*) AS result_count, "
                + MEAN_ERROR + " AS mean_absolute_error_kg" + RESULTS
                + " WHERE r.user_id = :userId AND r.equipment_id IS NOT NULL"
                + " GROUP BY r.equipment_id ORDER BY result_count DESC, r.equipment_id",
            user, (rs, row) -> new EquipmentError(rs.getString("equipment_id"), rs.getLong("result_count"),
                rounded(rs.getBigDecimal("mean_absolute_error_kg"))));
        return jdbc.queryForObject("SELECT " + MEASURES + RESULTS + " WHERE r.user_id = :userId", user,
            (rs, row) -> new WeightAnalytics(rs.getLong("result_count"), rs.getLong("adopted"),
                rs.getLong("modified"), rs.getLong("rejected"), rs.getLong("target_met"), rs.getLong("too_light"),
                rs.getLong("too_heavy"), rs.getLong("failures"),
                rounded(rs.getBigDecimal("mean_absolute_error_kg")), byEquipment));
    }

    /**
     * 지난 주들을 추천 버전별 합계로 한 번만 남긴다. 지금 동의한 실제 회원이 동의한 뒤에 기록한 결과만 세고,
     * 인원이 MIN_COHORT 보다 적으면 남기지 않는다.
     */
    public void aggregateWeeks(LocalDate today) {
        LocalDate thisWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        for (int i = CATCH_UP_WEEKS; i > 0; i--) {
            LocalDate week = thisWeek.minusWeeks(i);
            try {
                jdbc.update("INSERT INTO weight_feedback_weekly (week_start, engine_version, result_count, adopted,"
                        + " modified, rejected, target_met, too_light, too_heavy, failures, mean_absolute_error_kg)"
                        + " SELECT CAST(:week AS DATE), r.engine_version, " + MEASURES + RESULTS
                        + " JOIN weight_analytics_consents c ON c.user_id = r.user_id AND c.enabled = 1"
                        + " AND f.recorded_at >= c.changed_at"
                        + " JOIN user_profiles u ON u.user_id = r.user_id AND u.access_epoch = c.access_epoch"
                        + " AND u.is_deleted = 0 AND u.status = 'ACTIVE' AND u.sandbox_owner_id IS NULL"
                        + " WHERE f.recorded_at >= :from AND f.recorded_at < :to"
                        + " AND NOT EXISTS (SELECT 1 FROM weight_feedback_weekly w"
                        + " WHERE w.week_start = :week AND w.engine_version = r.engine_version)"
                        + " GROUP BY r.engine_version HAVING COUNT(DISTINCT r.user_id) >= :cohort",
                    new MapSqlParameterSource("week", week).addValue("from", utcStart(week))
                        .addValue("to", utcStart(week.plusWeeks(1))).addValue("cohort", MIN_COHORT));
            } catch (DuplicateKeyException e) {
                log.info("[weight-analytics] week={} already aggregated by another server", week);
            }
        }
    }

    private static LocalDateTime utcStart(LocalDate kstDate) {
        return kstDate.atStartOfDay(KST).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static String sum(String condition) {
        return " SUM(CASE WHEN " + condition + " THEN 1 ELSE 0 END)";
    }

    private static BigDecimal rounded(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }
}
