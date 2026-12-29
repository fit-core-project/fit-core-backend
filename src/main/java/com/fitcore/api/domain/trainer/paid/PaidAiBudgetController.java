package com.fitcore.api.domain.trainer.paid;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 역할과 상관없이 활성 계정 본인의 사용량만 보여 준다. 경로는 trainer 아래지만 fit.trainer.enabled 와 무관하다. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Trainer AI Budget API", description = "로그인한 본인의 하루 AI 요청 한도")
public class PaidAiBudgetController {
    private final PaidAiGate gate;

    @GetMapping("/api/trainer/ai-budget/me")
    @Operation(summary = "내 AI 사용량", description = "KST 하루 기준 기능별 요청 수입니다. 비용이 아닙니다.")
    public ResponseEntity<PaidAiUsage> mine() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gate.usage());
    }
}
