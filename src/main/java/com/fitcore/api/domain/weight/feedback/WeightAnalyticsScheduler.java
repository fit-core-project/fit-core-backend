package com.fitcore.api.domain.weight.feedback;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 탈퇴 계정을 완전히 지우는 04:00 작업 다음에 실행한다. 동의한 회원이 없으면 아무것도 남기지 않는다. */
@Component
@RequiredArgsConstructor
public class WeightAnalyticsScheduler {
    private final WeightAnalyticsService analytics;

    @Scheduled(cron = "0 40 4 * * MON", zone = "Asia/Seoul")
    public void aggregate() {
        analytics.aggregateWeeks(LocalDate.now(WeightAnalyticsService.KST));
    }
}
