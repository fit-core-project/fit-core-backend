package com.fitcore.api.domain.trainer.privacy;

/** 응답 시간 구간. 빠른 순서로 둔다(백분위 계산이 이 순서를 쓴다). */
public enum LatencyBucket {
    LT_1S(1_000),
    LT_3S(3_000),
    LT_10S(10_000),
    LT_30S(30_000),
    GE_30S(Long.MAX_VALUE),
    /** 재지 못한 호출. 백분위에서 뺀다. */
    UNKNOWN(-1);

    private final long upperMs;

    LatencyBucket(long upperMs) {
        this.upperMs = upperMs;
    }

    static LatencyBucket of(long latencyMs) {
        if (latencyMs < 0) {
            return UNKNOWN;
        }
        for (LatencyBucket bucket : values()) {
            if (latencyMs < bucket.upperMs) {
                return bucket;
            }
        }
        return GE_30S;
    }
}
