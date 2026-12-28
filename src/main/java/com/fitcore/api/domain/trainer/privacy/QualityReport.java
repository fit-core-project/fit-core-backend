package com.fitcore.api.domain.trainer.privacy;

import java.util.List;

import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/** 관리자용 집계. from 과 through 는 둘 다 포함하는 KST 날짜. */
public record QualityReport(String from, String through, int minCohort, List<FeatureQuality> features,
                            List<CorrectionCount> corrections, List<String> testSuggestions) {

    /** 이용자가 minCohort 명보다 적으면(0명 포함) suppressed 이고 숫자는 모두 null. */
    public record FeatureQuality(AiFeature feature, boolean suppressed, Long requests, Integer fallbackPercent,
                                 Integer failurePercent, LatencyBucket latencyP50, LatencyBucket latencyP95,
                                 List<CodeCount> errorCodes) {
    }

    /** 이 오류를 겪은 이용자가 minCohort 명 이상일 때만 만든다. */
    public record CodeCount(StatusReasonCode code, long count) {
    }

    /** members 는 minCohort 이상일 때만 만든다. */
    public record CorrectionCount(AiFeature feature, CorrectionType type, long members) {
    }
}
