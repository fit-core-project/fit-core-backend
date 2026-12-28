package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

/** 소유자 관리자 전용. SecurityConfig 의 /api/admin/accounts/** 규칙과 서비스의 requireAdmin 이 각각 확인한다. */
@RestController
@RequestMapping("/api/admin/accounts")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Account Admin API")
public class AccountDetailController {
    private final SecurityUtils securityUtils;
    private final AccountDetailService accountDetailService;

    @GetMapping("/{accountId}")
    @Operation(summary = "계정 상세 조회", description = "계정 요약과 지금 유효한 연결만 돌려줍니다. 공유한 기록은 포함하지 않습니다.")
    public ResponseEntity<AccountDetailResponse> detail(@PathVariable String accountId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(accountDetailService.detail(securityUtils.getCurrentUserId(), accountId));
    }
}
