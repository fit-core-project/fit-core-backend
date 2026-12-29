package com.fitcore.api.domain.research;

import java.math.BigDecimal;
import java.util.List;

/** 저장된 주간 평균. 날짜는 KST. */
public record ResearchReports(int minContributors, List<Week> reports) {

    public record Week(ResearchPurpose purpose, String weekStart, String weekEnd, String noticeVersion,
                       String dictionaryVersion, List<Metric> metrics) {
    }

    /** @param contributors 5 단위로 내린 인원. suppressed 면 contributors 와 mean 이 모두 null 이다. */
    public record Metric(String metric, String unit, boolean suppressed, Integer contributors, BigDecimal mean) {
    }
}
