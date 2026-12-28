package com.fitcore.api.domain.trainer.privacy;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * 소수집단 기준과 보관 기간. 설정으로 낮출 수 없게 상수로 둔다.
 * 동의 안내문이 이 값을 그대로 보여 주므로, 바꾸면 ConsentPurpose 의 version 도 올려야 한다.
 */
final class PrivacyPolicy {
    static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 집계를 보여 주는 최소 인원. */
    static final int MIN_COHORT = 10;
    /** 오류 코드를 따로 보여 주는 최소 건수. */
    static final int MIN_CODE_COUNT = 5;

    static final int RAW_RETENTION_DAYS = 30;
    static final int REPORT_RETENTION_DAYS = 180;

    private PrivacyPolicy() {
    }

    static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
