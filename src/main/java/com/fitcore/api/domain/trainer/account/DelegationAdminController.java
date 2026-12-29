package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.DelegationViews.AuditPage;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;
import com.fitcore.api.domain.trainer.account.DelegationViews.InviteCreated;
import com.fitcore.api.domain.trainer.account.DelegationViews.InviteRequest;
import com.fitcore.api.domain.trainer.account.DelegationViews.Overview;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 소유자 전용. SecurityConfig 의 /api/v1/admin/** 규칙과 서비스가 각각 확인한다. */
@RestController
@RequestMapping("/api/v1/admin/delegation")
@RequiredArgsConstructor
@Tag(name = "Delegation Admin API", description = "소유자가 운영자·연구자 권한을 초대하고 취소")
public class DelegationAdminController {
    private final SecurityUtils securityUtils;
    private final DelegationAdminService delegation;

    @GetMapping
    public Overview overview() {
        return delegation.overview(actor());
    }

    @PostMapping("/invites")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "초대 만들기", description = "24시간 동안 한 번 쓸 수 있는 토큰을 이 응답에서만 줍니다. 메일은 보내지 않습니다.")
    public InviteCreated invite(@Valid @RequestBody InviteRequest request) {
        return delegation.invite(actor(), request.email(), GrantType.valueOf(request.grantType()));
    }

    @DeleteMapping("/invites/{inviteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelInvite(@PathVariable String inviteId) {
        delegation.cancelInvite(actor(), inviteId);
    }

    @DeleteMapping("/grants/{grantId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable String grantId) {
        delegation.revoke(actor(), grantId);
    }

    @GetMapping("/audit")
    public AuditPage audit(
        @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return delegation.audit(actor(), page, size);
    }

    private String actor() {
        return securityUtils.getCurrentUserId();
    }
}
