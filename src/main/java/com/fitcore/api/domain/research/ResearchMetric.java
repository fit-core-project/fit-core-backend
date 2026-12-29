package com.fitcore.api.domain.research;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 보고서에 나올 수 있는 항목 전부. 한 사람은 항목마다 값 하나로만 들어가고, 그 값은 0 과 max 사이로 자른다.
 * 정의를 바꾸면 ResearchDictionary.VERSION 과 docs/research-data-dictionary.md 를 함께 고친다.
 *
 * <p>성별, 나이, 운동 이름 같은 구분으로 나누지 않는다. 나누면 합계에서 빼는 방법으로 가려진 소수를 알아낼 수 있다.
 */
enum ResearchMetric {

    WORKOUT_DAYS(ResearchPurpose.TRAINING, "days", 7, "0.5",
        "Distinct dates with a workout record in the week, per person.",
        "SELECT COUNT(DISTINCT s.workout_date) AS v FROM workout_sessions s" + Source.WORKOUTS),

    WORKING_SETS(ResearchPurpose.TRAINING, "sets", 200, "1",
        "Sets recorded as working sets in the week, per person. Warm-up and other set types are not counted.",
        "SELECT COUNT(*) AS v FROM workout_sessions s"
            + " JOIN workout_sets w ON w.workout_session_id = s.workout_session_id AND w.set_type = 'working'"
            + Source.WORKOUTS),

    WORKOUT_MINUTES(ResearchPurpose.TRAINING, "minutes", 300, "5",
        "Average duration of one workout in the week, per person. Workouts without a duration are left out.",
        "SELECT AVG(s.duration_min * 1.0) AS v FROM workout_sessions s" + Source.WORKOUTS_WITH_DURATION),

    DIET_LOG_DAYS(ResearchPurpose.NUTRITION, "days", 7, "0.5",
        "Distinct dates with a diet record in the week, per person.",
        "SELECT COUNT(DISTINCT d.log_date) AS v FROM diet_logs d" + Source.DIETS),

    KCAL_PER_LOGGED_DAY(ResearchPurpose.NUTRITION, "kcal", 6000, "50",
        "Recorded energy divided by the number of dates with a diet record, per person. Unrecorded meals are missing.",
        "SELECT SUM(d.kcal) * 1.0 / COUNT(DISTINCT d.log_date) AS v FROM diet_logs d" + Source.DIETS),

    PROTEIN_PER_LOGGED_DAY(ResearchPurpose.NUTRITION, "g", 400, "5",
        "Recorded protein divided by the number of dates with a protein value, per person.",
        "SELECT SUM(d.protein_g) * 1.0 / COUNT(DISTINCT d.log_date) AS v FROM diet_logs d"
            + Source.DIETS_WITH_PROTEIN),

    RECOMMENDATION_RESULTS(ResearchPurpose.RECOMMENDATION, "results", 200, "1",
        "Weight recommendations made and answered in the week, per person.",
        "SELECT COUNT(*) AS v" + Source.RECOMMENDATIONS),

    RECOMMENDATION_ADOPTED(ResearchPurpose.RECOMMENDATION, "percent", 100, "5",
        "Share of those answered recommendations that were accepted unchanged, per person.",
        "SELECT SUM(CASE WHEN f.decision = 'ACCEPTED' THEN 1 ELSE 0 END) * 100.0 / COUNT(*) AS v"
            + Source.RECOMMENDATIONS);

    private final ResearchPurpose purpose;
    private final String unit;
    private final int max;
    private final BigDecimal roundingStep;
    private final String description;
    private final String valuePerPerson;

    ResearchMetric(ResearchPurpose purpose, String unit, int max, String roundingStep, String description,
                   String valuePerPerson) {
        this.purpose = purpose;
        this.unit = unit;
        this.max = max;
        this.roundingStep = new BigDecimal(roundingStep);
        this.description = description;
        this.valuePerPerson = valuePerPerson;
    }

    static List<ResearchMetric> of(ResearchPurpose purpose) {
        return Arrays.stream(values()).filter(metric -> metric.purpose == purpose).toList();
    }

    String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    ResearchPurpose purpose() {
        return purpose;
    }

    String unit() {
        return unit;
    }

    int max() {
        return max;
    }

    BigDecimal roundingStep() {
        return roundingStep;
    }

    String description() {
        return description;
    }

    /** 한 사람의 값은 DB 밖으로 나오지 않는다. 결과는 언제나 인원, 최소, 최대, 합계 한 줄이다. */
    String summarySql() {
        return "SELECT COUNT(*) AS people, MIN(v) AS lowest, MAX(v) AS highest, SUM(v) AS total FROM"
            + " (SELECT GREATEST(0, LEAST(p.v, " + max + ")) AS v FROM (" + valuePerPerson + ") p) bounded";
    }

    /**
     * 주 안의 날짜이면서 그 주가 시작된 뒤에 입력한 기록만 쓴다. 동의는 늘 그 주보다 먼저이므로 동의 전에 입력한 기록은
     * 날짜가 주 안이어도 빠진다. 사용자 표와 조인하면 운영 DB 의 콜레이션이 다를 때 실패하므로 id 는 값으로 넘긴다.
     *
     * <p>workout_sessions 와 diet_logs 의 created_at 은 서버 시간대, 추천 표의 시각은 UTC 로 저장돼 있다.
     */
    private static final class Source {
        private static final String WORKOUT_WEEK = " WHERE s.user_id IN (:userIds)"
            + " AND s.workout_date >= :weekStart AND s.workout_date < :weekEnd AND s.created_at >= :startServerTime";
        private static final String WORKOUTS = WORKOUT_WEEK + " GROUP BY s.user_id";
        private static final String WORKOUTS_WITH_DURATION =
            WORKOUT_WEEK + " AND s.duration_min IS NOT NULL GROUP BY s.user_id";

        private static final String DIET_WEEK = " WHERE d.user_id IN (:userIds) AND d.is_deleted = 0"
            + " AND d.log_date >= :weekStart AND d.log_date < :weekEnd AND d.created_at >= :startServerTime";
        private static final String DIETS = DIET_WEEK + " GROUP BY d.user_id";
        private static final String DIETS_WITH_PROTEIN =
            DIET_WEEK + " AND d.protein_g IS NOT NULL GROUP BY d.user_id";

        private static final String RECOMMENDATIONS = " FROM weight_feedback f"
            + " JOIN weight_recommendations r ON r.recommendation_id = f.recommendation_id"
            + " WHERE r.user_id IN (:userIds) AND r.created_at >= :startUtc"
            + " AND f.recorded_at >= :startUtc AND f.recorded_at < :endUtc GROUP BY r.user_id";
    }
}
