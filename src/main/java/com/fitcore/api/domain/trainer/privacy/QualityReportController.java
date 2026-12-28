package com.fitcore.api.domain.trainer.privacy;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

import lombok.RequiredArgsConstructor;

/** 저장된 보고서만 읽는다. 기간이나 조건을 받지 않아, 조건을 바꿔 가며 소수집단을 추려 낼 수 없다. */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "analytics-enabled"}, havingValue = "true")
public class QualityReportController {

    private final QualityReportService reportService;
    private final SecurityUtils securityUtils;

    @GetMapping("/api/trainer/privacy/reports")
    public ResponseEntity<List<QualityReport>> recentReports() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(reportService.recentReports(securityUtils.getCurrentUserId()));
    }
}
