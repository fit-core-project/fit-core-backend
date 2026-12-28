package com.fitcore.api.domain.trainer.cost;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 소유자 관리자 전용 조회. 한도, 주기, 사용액을 바꾸는 경로는 두지 않는다. */
@RestController
@RequiredArgsConstructor
@Tag(name = "AI Budget Admin API", description = "유료 AI 금액 한도 조회")
public class AiBudgetAdminController {
    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final AiBudgetService budget;

    /** 핸들러보다 먼저 실행되므로 오류 응답도 캐시되지 않는다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping("/api/admin/ai-budget")
    public AdminAiBudget status() {
        trainerAccess.requireAdmin(securityUtils.getCurrentUserId());
        return budget.adminView();
    }

    @ExceptionHandler(AiBudgetException.class)
    public ResponseEntity<ErrorResponse> handle(AiBudgetException e) {
        HttpStatus status = HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(ErrorResponse.builder()
            .status(status.value())
            .error(status.name())
            .code(e.getReason().name())
            .message("AI 예산 정보를 불러오지 못했습니다.")
            .build());
    }
}
