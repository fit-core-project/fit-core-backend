package com.fitcore.api.domain.research;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * 끝난 주 하나의 평균을 한 번만 만든다. 다시 계산하거나 구간을 고를 수 있으면 한 명이 들어오거나 나간 앞뒤를 비교해
 * 그 사람의 값을 알아낼 수 있다.
 */
@Component
@RequiredArgsConstructor
class ResearchReportBuilder {

    private static final String CONSENTED = " WHERE c.purpose = :purpose AND c.ended_at IS NULL"
        + " AND c.notice_version = :version AND c.counted_from <= :weekStart";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 그 주가 시작되기 전부터 지금까지 동의가 이어진 회원만 센다. 동의 행을 잠가, 철회가 끝난 뒤에 저장되는 보고서에 그 회원이
     * 들어가지 않게 한다. 잠금을 기다린 뒤의 값을 읽어야 하므로 READ COMMITTED 다.
     *
     * @param weekStart 이미 끝난 주의 월요일(KST)
     * @return 새로 저장했는지. 이미 있거나, 만드는 동안 탈퇴·정지된 회원이 있어 다음 실행으로 미루면 false
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean create(ResearchPurpose purpose, LocalDate weekStart) {
        LocalDate weekEnd = weekStart.plusWeeks(1);
        MapSqlParameterSource params = new MapSqlParameterSource("purpose", purpose.name())
            .addValue("version", purpose.version())
            .addValue("weekStart", weekStart).addValue("weekEnd", weekEnd)
            .addValue("startServerTime", startOf(weekStart, ZoneId.systemDefault()))
            .addValue("startUtc", startOf(weekStart, ZoneOffset.UTC))
            .addValue("endUtc", startOf(weekEnd, ZoneOffset.UTC));
        Integer existing = jdbc.queryForObject(
            "SELECT COUNT(*) FROM research_reports WHERE purpose = :purpose AND week_start = :weekStart",
            params, Integer.class);
        if (existing == null || existing > 0) {
            return false;
        }

        jdbc.queryForList("SELECT c.consent_id FROM research_consents c" + CONSENTED
            + " ORDER BY c.consent_id FOR UPDATE", params, Long.class);
        Set<String> cohort = cohort(params);
        // 기준에 못 미치면 기록을 읽지 않는다.
        boolean enough = cohort.size() >= ResearchPolicy.MIN_CONTRIBUTORS;
        params.addValue("userIds", cohort).addValue("now", ResearchPolicy.utcNow())
            .addValue("dictionaryVersion", ResearchDictionary.VERSION);
        for (ResearchMetric metric : ResearchMetric.of(purpose)) {
            save(metric, enough ? summarize(metric, params) : Average.SUPPRESSED, params);
        }

        // 계정의 정지와 탈퇴는 동의 행을 잠그지 않으므로 저장하기 직전에 다시 확인한다.
        if (!cohort(params).equals(cohort)) {
            throw new CohortChangedException();
        }
        return true;
    }

    /** 다 만들었지만 그 사이 대상이 바뀌어 버린다. 트랜잭션을 되돌리므로 아무것도 저장되지 않는다. */
    static final class CohortChangedException extends RuntimeException {
        private CohortChangedException() {
            super("Research cohort changed while the report was being created.");
        }
    }

    @Transactional
    public void purge(LocalDate today) {
        jdbc.update("DELETE FROM research_reports WHERE week_start < :cutoff",
            new MapSqlParameterSource("cutoff", today.minusDays(ResearchPolicy.REPORT_RETENTION_DAYS)));
    }

    /** 안내문 버전, 계정의 epoch, 역할과 상태, 샌드박스 여부를 지금 값으로 확인한다. */
    private Set<String> cohort(MapSqlParameterSource params) {
        return new TreeSet<>(jdbc.queryForList(
            "SELECT c.user_id FROM research_consents c JOIN user_profiles u ON u.user_id = c.user_id" + CONSENTED
                + " AND u.access_epoch = c.access_epoch AND " + ResearchConsentService.ELIGIBLE,
            params, String.class));
    }

    private Average summarize(ResearchMetric metric, MapSqlParameterSource params) {
        return jdbc.queryForObject(metric.summarySql(), params, (rs, row) -> Average.of(metric.roundingStep(),
            rs.getLong("people"), rs.getBigDecimal("lowest"), rs.getBigDecimal("highest"), rs.getBigDecimal("total")));
    }

    private void save(ResearchMetric metric, Average average, MapSqlParameterSource params) {
        jdbc.update("INSERT INTO research_reports (purpose, week_start, metric, unit, contributors, mean_value,"
                + " notice_version, dictionary_version, created_at) VALUES (:purpose, :weekStart, :metric, :unit,"
                + " :contributors, :mean, :version, :dictionaryVersion, :now)",
            new MapSqlParameterSource(params.getValues()).addValue("metric", metric.code())
                .addValue("unit", metric.unit()).addValue("contributors", average.contributors())
                .addValue("mean", average.mean()));
    }

    private static LocalDateTime startOf(LocalDate kstDate, ZoneId zone) {
        return kstDate.atStartOfDay(ResearchPolicy.KST).withZoneSameInstant(zone).toLocalDateTime();
    }

    /** 저장해도 되는 값. 보여 줄 수 없으면 둘 다 null 이고 이유는 남기지 않는다. */
    record Average(Integer contributors, BigDecimal mean) {
        static final Average SUPPRESSED = new Average(null, null);

        /**
         * 인원이 모자라거나, 모두 값이 같아 평균이 곧 각자의 값이거나, 한 사람이 합계의 절반을 넘게 차지하면 가린다.
         */
        static Average of(BigDecimal step, long people, BigDecimal lowest, BigDecimal highest, BigDecimal total) {
            if (people < ResearchPolicy.MIN_CONTRIBUTORS || lowest.compareTo(highest) == 0
                || highest.add(highest).compareTo(total) > 0) {
                return SUPPRESSED;
            }
            BigDecimal mean = total.divide(BigDecimal.valueOf(people), 6, RoundingMode.HALF_UP)
                .divide(step, 0, RoundingMode.HALF_UP).multiply(step).setScale(2, RoundingMode.UNNECESSARY);
            int rounding = ResearchPolicy.CONTRIBUTOR_ROUNDING;
            return new Average(Math.toIntExact(people / rounding * rounding), mean);
        }
    }
}
