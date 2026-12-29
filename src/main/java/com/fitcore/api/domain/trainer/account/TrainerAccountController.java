package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerMe;
import com.fitcore.api.global.common.util.SecurityUtils;

@RestController
@RequiredArgsConstructor
@Tag(name = "Trainer Account API", description = "본인 역할 조회와 예전 트레이너 신청 기록의 확인·취소")
public class TrainerAccountController {
    private final SecurityUtils securityUtils;
    private final TrainerAccountService trainerAccountService;

    @GetMapping("/api/trainer/me")
    public ResponseEntity<TrainerMe> me() {
        return ResponseEntity.ok(trainerAccountService.me(securityUtils.getCurrentUserId()));
    }

    @GetMapping("/api/trainer-applications/me")
    public ResponseEntity<TrainerApplicationResponse> myApplication() {
        return ResponseEntity.ok(trainerAccountService.mine(securityUtils.getCurrentUserId()));
    }

    @DeleteMapping("/api/trainer-applications/me")
    public ResponseEntity<Void> cancel() {
        trainerAccountService.cancel(securityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
