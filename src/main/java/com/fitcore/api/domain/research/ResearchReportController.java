package com.fitcore.api.domain.research;

import java.nio.charset.StandardCharsets;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

import lombok.RequiredArgsConstructor;

/** 연구 열람 권한이 있는 사람만 본다. 보고서를 만들거나 구간을 고르는 요청은 일부러 두지 않는다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/research")
public class ResearchReportController {
    private static final MediaType CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final ResearchReportService reports;
    private final SecurityUtils securityUtils;

    @GetMapping("/reports")
    public ResponseEntity<ResearchReports> reports(@RequestParam(required = false) ResearchPurpose purpose) {
        return noStore().body(reports.reports(securityUtils.getCurrentUserId(), purpose));
    }

    @GetMapping("/reports/export")
    public ResponseEntity<String> export(@RequestParam(required = false) ResearchPurpose purpose) {
        String csv = reports.csv(securityUtils.getCurrentUserId(), purpose);
        return noStore().contentType(CSV)
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("fitcore-research.csv").build().toString())
            .body(csv);
    }

    @GetMapping("/dictionary")
    public ResponseEntity<ResearchDictionary> dictionary() {
        return noStore().body(reports.dictionary(securityUtils.getCurrentUserId()));
    }

    private static ResponseEntity.BodyBuilder noStore() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore());
    }
}
