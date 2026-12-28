package com.fitcore.api.domain.trainer.privacy;

import java.time.LocalDate;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/** 집계는 기능이 꺼져 있으면 아무 일도 하지 않는다. 삭제는 기능과 관계없이 실행한다. */
@Component
@RequiredArgsConstructor
public class PrivacyScheduler {

    private final QualityReportService reportService;
    private final PrivacyRetentionService retentionService;

    @Scheduled(cron = "0 30 3 * * MON,WED,FRI", zone = "Asia/Seoul")
    public void createReport() {
        reportService.createReport(LocalDate.now(PrivacyPolicy.KST));
    }

    /** 탈퇴 계정을 완전히 지우는 04:00 작업 다음에 실행한다. */
    @Scheduled(cron = "0 20 4 * * *", zone = "Asia/Seoul")
    public void purge() {
        retentionService.purge(LocalDate.now(PrivacyPolicy.KST));
    }
}
