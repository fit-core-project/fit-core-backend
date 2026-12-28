package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.AccountViews.AdminCapacityRequest;
import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 소유자 관리자 전용. 권한은 AccountAdminController 와 같이 SecurityConfig 와 서비스가 각각 확인한다. */
@RestController
@RequestMapping("/api/admin/trainers/{accountId}/capacity")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Trainer Capacity Admin API", description = "트레이너별 최대 활성 회원 수 조회와 변경")
public class TrainerCapacityAdminController {
    private final SecurityUtils securityUtils;
    private final AccountAdminService accountAdminService;

    @GetMapping
    public ResponseEntity<Capacity> capacity(@PathVariable String accountId) {
        return noStore(accountAdminService.capacity(securityUtils.getCurrentUserId(), accountId));
    }

    @PutMapping
    public ResponseEntity<Capacity> changeCapacity(
        @PathVariable String accountId, @RequestBody AdminCapacityRequest request) {
        return noStore(accountAdminService.changeCapacity(securityUtils.getCurrentUserId(), accountId, request));
    }

    private static ResponseEntity<Capacity> noStore(Capacity capacity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(capacity);
    }
}
