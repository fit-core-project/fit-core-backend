package com.fitcore.api.domain.trainer.privacy;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/** 월·수·금 집계. 구간은 직전 보고서가 끝난 날부터라 겹치지 않고, 한 번 건너뛰면 다음 보고서가 이어서 담는다. */
@Service
public class QualityReportService {

    static final Set<DayOfWeek> RUN_DAYS = Set.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY);
    private static final int RECENT_LIMIT = 12;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final PrivacyAccessGate access;
    private final PrivacyRetentionService retention;
    private final boolean enabled;

    QualityReportService(JdbcTemplate jdbc, ObjectMapper objectMapper, PrivacyAccessGate access,
                         PrivacyRetentionService retention,
                         @Value("${fit.trainer.enabled:false}") boolean trainerEnabled,
                         @Value("${fit.trainer.analytics-enabled:false}") boolean analyticsEnabled) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.access = access;
        this.retention = retention;
        this.enabled = trainerEnabled && analyticsEnabled;
    }

    /** 어제까지의 구간을 집계한다. 이미 있거나 기능이 꺼져 있으면 false. */
    public boolean createReport(LocalDate today) {
        if (!enabled) {
            return false;
        }
        LocalDate lastEnd = jdbc.queryForObject("SELECT MAX(window_end) FROM trainer_privacy_reports", LocalDate.class);
        LocalDate start = lastEnd == null ? previousRunDay(today) : lastEnd;
        LocalDate oldest = today.minusDays(PrivacyPolicy.RAW_RETENTION_DAYS);
        if (start.isBefore(oldest)) {
            start = oldest;
        }
        if (!start.isBefore(today)) {
            return false;
        }

        retention.dropIneffectiveCorrections();
        String payload = write(aggregate(start, today));
        try {
            jdbc.update("INSERT INTO trainer_privacy_reports (window_end, window_start, payload, created_at)"
                + " VALUES (?, ?, ?, ?)", today, start, payload, PrivacyPolicy.utcNow());
            return true;
        } catch (DuplicateKeyException e) {
            return false; // 다른 서버가 먼저 만들었다.
        }
    }

    public List<QualityReport> recentReports(String userId) {
        access.requireAdmin(userId);
        return jdbc.queryForList(
                "SELECT payload FROM trainer_privacy_reports ORDER BY window_end DESC LIMIT " + RECENT_LIMIT, String.class)
            .stream().map(this::read).toList();
    }

    private QualityReport aggregate(LocalDate start, LocalDate end) {
        // 기준 인원이 모인 오류 코드. AiQualityHook.ALL_CODES 가 있으면 기능 전체도 기준을 넘는다.
        Map<AiFeature, Set<String>> visible = new EnumMap<>(AiFeature.class);
        jdbc.query("SELECT feature, reason_code FROM trainer_privacy_ai_contributors"
                + " WHERE metric_date >= ? AND metric_date < ? AND contributors >= ? GROUP BY feature, reason_code",
            (RowCallbackHandler) rs -> visible
                .computeIfAbsent(AiFeature.valueOf(rs.getString("feature")), key -> new HashSet<>())
                .add(rs.getString("reason_code")),
            start, end, PrivacyPolicy.MIN_COHORT);

        List<Cell> cells = jdbc.query(
            "SELECT feature, outcome, reason_code, latency_bucket, SUM(call_count) AS calls FROM trainer_privacy_ai_daily"
                + " WHERE metric_date >= ? AND metric_date < ? GROUP BY feature, outcome, reason_code, latency_bucket",
            (rs, n) -> new Cell(AiFeature.valueOf(rs.getString("feature")),
                GenerationStatus.valueOf(rs.getString("outcome")), StatusReasonCode.valueOf(rs.getString("reason_code")),
                LatencyBucket.valueOf(rs.getString("latency_bucket")), rs.getLong("calls")),
            start, end);

        List<QualityReport.FeatureQuality> features = Arrays.stream(AiFeature.values())
            .map(feature -> summarize(feature, visible.getOrDefault(feature, Set.of()),
                cells.stream().filter(cell -> cell.feature() == feature).toList()))
            .toList();

        List<QualityReport.CorrectionCount> corrections = jdbc.query(
            "SELECT feature, correction_type, COUNT(DISTINCT subject_key) AS members FROM trainer_privacy_corrections"
                + " WHERE occurred_on >= ? AND occurred_on < ? GROUP BY feature, correction_type"
                + " HAVING COUNT(DISTINCT subject_key) >= ? ORDER BY feature, correction_type",
            (rs, n) -> new QualityReport.CorrectionCount(AiFeature.valueOf(rs.getString("feature")),
                CorrectionType.valueOf(rs.getString("correction_type")), rs.getLong("members")),
            start, end, PrivacyPolicy.MIN_COHORT);

        // 보고서에 실제로 나온 항목에서만 제안한다. 가려진 오류가 제안으로 드러나지 않게 한다.
        Set<String> suggestions = new LinkedHashSet<>();
        features.forEach(feature -> feature.errorCodes()
            .forEach(error -> suggestions.add(RegressionSuggestions.forCode(error.code()))));
        corrections.forEach(correction -> suggestions.add(RegressionSuggestions.forCorrection(correction.type())));

        return new QualityReport(start.toString(), end.minusDays(1).toString(), PrivacyPolicy.MIN_COHORT,
            features, corrections, List.copyOf(suggestions));
    }

    private static QualityReport.FeatureQuality summarize(AiFeature feature, Set<String> visible, List<Cell> cells) {
        long total = count(cells, cell -> true);
        if (!visible.contains(AiQualityHook.ALL_CODES) || total == 0) {
            return new QualityReport.FeatureQuality(feature, true, null, null, null, null, null, List.of());
        }
        List<QualityReport.CodeCount> errorCodes = Arrays.stream(StatusReasonCode.values())
            .filter(code -> visible.contains(code.name()))
            .map(code -> new QualityReport.CodeCount(code,
                count(cells, cell -> cell.outcome() != GenerationStatus.success && cell.code() == code)))
            .toList();
        return new QualityReport.FeatureQuality(feature, false, total,
            percent(count(cells, cell -> cell.outcome() == GenerationStatus.fallback), total),
            percent(count(cells, cell -> cell.outcome() == GenerationStatus.failed), total),
            percentile(cells, 0.5), percentile(cells, 0.95), errorCodes);
    }

    private static LatencyBucket percentile(List<Cell> cells, double quantile) {
        long measured = count(cells, cell -> cell.latency() != LatencyBucket.UNKNOWN);
        long rank = (long) Math.ceil(measured * quantile);
        long seen = 0;
        for (LatencyBucket bucket : LatencyBucket.values()) {
            if (bucket == LatencyBucket.UNKNOWN) {
                break;
            }
            seen += count(cells, cell -> cell.latency() == bucket);
            if (seen > 0 && seen >= rank) {
                return bucket;
            }
        }
        return null;
    }

    private static long count(List<Cell> cells, Predicate<Cell> filter) {
        return cells.stream().filter(filter).mapToLong(Cell::calls).sum();
    }

    private static int percent(long part, long total) {
        return (int) Math.round(100.0 * part / total);
    }

    private static LocalDate previousRunDay(LocalDate today) {
        LocalDate day = today.minusDays(1);
        while (!RUN_DAYS.contains(day.getDayOfWeek())) {
            day = day.minusDays(1);
        }
        return day;
    }

    private String write(QualityReport report) {
        try {
            return objectMapper.writeValueAsString(report);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Quality report could not be serialized.", e);
        }
    }

    private QualityReport read(String payload) {
        try {
            return objectMapper.readerFor(QualityReport.class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored quality report could not be read.", e);
        }
    }

    private record Cell(AiFeature feature, GenerationStatus outcome, StatusReasonCode code, LatencyBucket latency,
                        long calls) {
    }
}
