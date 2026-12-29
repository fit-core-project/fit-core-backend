package com.fitcore.api.domain.research;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/** 저장된 주간 평균을 그대로 읽는다. 회원의 기록이나 동의 표는 읽지 않는다. 권한 확인이 트랜잭션 밖에 있도록 여기서는 열지 않는다. */
@Service
@RequiredArgsConstructor
public class ResearchReportService {

    private final NamedParameterJdbcTemplate jdbc;
    private final ResearchAccess access;

    /** @param purpose null 이면 모든 목적 */
    public ResearchReports reports(String userId, ResearchPurpose purpose) {
        return access.read(userId, () -> new ResearchReports(ResearchPolicy.MIN_CONTRIBUTORS, weeks(purpose)));
    }

    /** 숫자, 날짜와 코드뿐이라 따옴표가 필요한 값이 없다. 다 만든 뒤 권한을 다시 확인하므로 나눠서 보내지 않는다. */
    public String csv(String userId, ResearchPurpose purpose) {
        return access.read(userId, () -> {
            StringBuilder csv = new StringBuilder(ResearchDictionary.FIELDS.stream()
                .map(ResearchDictionary.Field::name).collect(Collectors.joining(","))).append("\r\n");
            for (ResearchReports.Week week : weeks(purpose)) {
                for (ResearchReports.Metric metric : week.metrics()) {
                    csv.append(String.join(",", week.purpose().name(), week.weekStart(), week.weekEnd(),
                        metric.metric(), metric.unit(), String.valueOf(metric.suppressed()),
                        metric.suppressed() ? "" : metric.contributors().toString(),
                        metric.suppressed() ? "" : metric.mean().toPlainString(),
                        week.noticeVersion(), week.dictionaryVersion())).append("\r\n");
                }
            }
            return csv.toString();
        });
    }

    public ResearchDictionary dictionary(String userId) {
        return access.read(userId, () -> ResearchDictionary.CURRENT);
    }

    private List<ResearchReports.Week> weeks(ResearchPurpose purpose) {
        Map<List<String>, ResearchReports.Week> weeks = new LinkedHashMap<>();
        jdbc.query("SELECT purpose, week_start, metric, unit, contributors, mean_value, notice_version, dictionary_version"
                + " FROM research_reports" + (purpose == null ? "" : " WHERE purpose = :purpose")
                + " ORDER BY week_start DESC, purpose, metric",
            new MapSqlParameterSource("purpose", purpose == null ? null : purpose.name()),
            (RowCallbackHandler) rs -> {
                String code = rs.getString("purpose");
                LocalDate start = rs.getObject("week_start", LocalDate.class);
                String noticeVersion = rs.getString("notice_version");
                String dictionaryVersion = rs.getString("dictionary_version");
                Integer contributors = rs.getObject("contributors", Integer.class);
                weeks.computeIfAbsent(List.of(code, start.toString()), key -> new ResearchReports.Week(
                        ResearchPurpose.valueOf(code), start.toString(), start.plusDays(6).toString(), noticeVersion,
                        dictionaryVersion, new ArrayList<>()))
                    .metrics().add(new ResearchReports.Metric(rs.getString("metric"), rs.getString("unit"),
                        contributors == null, contributors, rs.getBigDecimal("mean_value")));
            });
        return List.copyOf(weeks.values());
    }
}
