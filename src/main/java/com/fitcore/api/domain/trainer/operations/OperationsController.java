package com.fitcore.api.domain.trainer.operations;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

/** 소유자와 운영자 전용 조회. 권한은 서비스가 확인한다. 백업과 메모리도 다루므로 fit.trainer.enabled 와 관계없이 열려 있다. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Operations API", description = "소유자와 운영자용 운영 지표 조회")
public class OperationsController {
    private final SecurityUtils securityUtils;
    private final OperationsService operations;

    @GetMapping("/api/trainer/admin/operations")
    public ResponseEntity<OperationsReport> report() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(operations.report(securityUtils.getCurrentUserId()));
    }
}
