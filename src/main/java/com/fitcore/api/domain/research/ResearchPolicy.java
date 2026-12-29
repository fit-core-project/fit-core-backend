package com.fitcore.api.domain.research;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * 소수집단 기준과 보관 기간. 설정으로 낮출 수 없게 상수로 둔다.
 * 동의 안내문이 이 값을 그대로 보여 주므로, 바꾸면 ResearchPurpose 의 version 도 올려야 한다.
 */
final class ResearchPolicy {
    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 평균 하나를 보여 주는 데 필요한 최소 인원. */
    static final int MIN_CONTRIBUTORS = 10;

    /** 인원은 이 단위로 내려서 저장한다. 한 명이 늘거나 준 것이 그대로 드러나지 않게 한다. */
    static final int CONTRIBUTOR_ROUNDING = 5;

    static final int REPORT_RETENTION_DAYS = 730;

    private ResearchPolicy() {
    }

    static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
