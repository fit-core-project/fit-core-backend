package com.fitcore.api.domain.trainer.paid;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 화면 안내용이다. 여기서 true 를 받았어도 유료 요청마다 다시 확인한다. */
@RestController
@RequiredArgsConstructor
@Tag(name = "AI Readiness API", description = "선불 AI 준비 상태")
public class PaidAiReadinessController {
    private final PaidAiGate gate;

    @GetMapping("/api/v1/ai/readiness")
    @Operation(summary = "선불 AI 준비 상태", description = "확인하지 못하면 이유 없이 paidReady=false 입니다.")
    public ResponseEntity<PaidAiReady> readiness() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gate.readiness());
    }
}
