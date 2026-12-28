package com.fitcore.api.domain.trainer.account;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationRequest;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerMe;
import com.fitcore.api.global.common.util.SecurityUtils;

@RestController
@RequiredArgsConstructor
@Tag(name = "Trainer Account API", description = "본인 역할 조회와 트레이너 신청")
public class TrainerAccountController {
    private final SecurityUtils securityUtils;
    private final TrainerAccountService trainerAccountService;

    @GetMapping("/api/trainer/me")
    public ResponseEntity<TrainerMe> me() {
        return ResponseEntity.ok(trainerAccountService.me(securityUtils.getCurrentUserId()));
    }

    @PostMapping("/api/trainer-applications")
    public ResponseEntity<TrainerApplicationResponse> apply(@Valid @RequestBody TrainerApplicationRequest request) {
        TrainerAccountService.ApplyResult result =
            trainerAccountService.apply(securityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.application());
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
