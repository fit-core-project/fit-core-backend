package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSearchRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSummary;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminActionResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAuditLogResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminDecisionRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminRestoreRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminRoleRequest;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 관리자 전용. SecurityConfig 의 경로 규칙과 서비스가 각각 확인한다. 역할을 바꾸는 요청은 서비스가 소유자만 허용한다. */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
@Tag(name = "Account Admin API", description = "계정·역할 관리와 관리 이력")
public class AccountAdminController {
    private final SecurityUtils securityUtils;
    private final AccountAdminService accountAdminService;

    /** 검색어가 접근 로그에 남지 않도록 본문으로 받는다. */
    @PostMapping("/accounts/search")
    public ResponseEntity<Page<AdminAccountSummary>> search(@Valid @RequestBody AdminAccountSearchRequest request) {
        return ResponseEntity.ok(accountAdminService.search(actor(), request));
    }

    @PostMapping("/accounts/{accountId}/role")
    @Operation(summary = "역할 변경",
        description = "소유자만 활성 계정의 역할을 회원, 트레이너, 관리자 중 하나로 바꿉니다."
            + " 바뀐 계정은 다시 로그인해야 하고 기존 연결과 공유는 끝납니다.")
    public ResponseEntity<Void> changeRole(
        @PathVariable String accountId, @Valid @RequestBody AdminRoleRequest request) {
        accountAdminService.changeRole(actor(), accountId, AccountRole.valueOf(request.role()));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/accounts/{accountId}/suspend")
    public ResponseEntity<AdminActionResponse> suspend(
        @PathVariable String accountId, @Valid @RequestBody AdminDecisionRequest request) {
        return ResponseEntity.ok(accountAdminService.suspend(actor(), accountId, request.reasonCode()));
    }

    @PostMapping("/accounts/{accountId}/restore")
    public ResponseEntity<AdminActionResponse> restore(
        @PathVariable String accountId, @Valid @RequestBody AdminRestoreRequest request) {
        return ResponseEntity.ok(accountAdminService.restore(
            actor(), accountId, request.reasonCode(), Boolean.TRUE.equals(request.restoreTrainer())));
    }

    @PostMapping("/trainers/{accountId}/revoke")
    public ResponseEntity<AdminActionResponse> revokeTrainer(
        @PathVariable String accountId, @Valid @RequestBody AdminDecisionRequest request) {
        return ResponseEntity.ok(accountAdminService.revokeTrainer(actor(), accountId, request.reasonCode()));
    }

    @GetMapping("/audit-logs")
    public ResponseEntity<Page<AdminAuditLogResponse>> auditLogs(
        @RequestParam(required = false) AccountAuditAction action,
        @RequestParam(required = false) String targetId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(accountAdminService.listAudit(actor(), action, targetId, page, size));
    }

    private String actor() {
        return securityUtils.getCurrentUserId();
    }
}
