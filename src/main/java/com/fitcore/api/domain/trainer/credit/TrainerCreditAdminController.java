package com.fitcore.api.domain.trainer.credit;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditAccount;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditAdjustment;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeKind;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeRequest;
import com.fitcore.api.domain.trainer.credit.TrainerCreditViews.CreditChangeResponse;
import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 확인된 소유자 전용. SecurityConfig 는 /api/trainer/** 에 로그인만 요구하므로 소유자인지는 여기와 서비스가 확인한다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/admin/credits")
@Tag(name = "Trainer Credit Admin API", description = "소유자의 트레이너 크레딧 지급·회수와 이력")
class TrainerCreditAdminController {
    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final TrainerCreditAdminService credits;

    /** 본문을 읽기 전에 실행된다. 소유자가 아니면 입력이 맞는지도 알 수 없고, 오류 응답도 캐시되지 않는다. */
    @ModelAttribute
    void requireOwner(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        trainerAccess.requireOwner(securityUtils.getCurrentUserId());
    }

    @GetMapping
    Page<CreditAccount> accounts(@RequestParam(required = false) Integer page,
                                 @RequestParam(required = false) Integer size) {
        return credits.accounts(securityUtils.getCurrentUserId(), page, size);
    }

    @GetMapping("/{trainerId}")
    CreditAccount account(@PathVariable String trainerId) {
        return credits.account(securityUtils.getCurrentUserId(), trainerId);
    }

    @GetMapping("/{trainerId}/history")
    Page<CreditAdjustment> history(@PathVariable String trainerId, @RequestParam(required = false) Integer page,
                                   @RequestParam(required = false) Integer size) {
        return credits.history(securityUtils.getCurrentUserId(), trainerId, page, size);
    }

    @PostMapping("/{trainerId}/grant")
    CreditChangeResponse grant(@PathVariable String trainerId, @RequestBody CreditChangeRequest request) {
        return credits.change(securityUtils.getCurrentUserId(), trainerId, CreditChangeKind.GRANT, request);
    }

    @PostMapping("/{trainerId}/revoke")
    CreditChangeResponse revoke(@PathVariable String trainerId, @RequestBody CreditChangeRequest request) {
        return credits.change(securityUtils.getCurrentUserId(), trainerId, CreditChangeKind.REVOKE, request);
    }

    @ExceptionHandler(TrainerCreditException.class)
    ResponseEntity<ErrorResponse> handle(TrainerCreditException e) {
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    /** 다른 트레이너에게 같은 requestId 를 동시에 보냈거나 잠금을 얻지 못했다. 그 트랜잭션은 모두 취소됐다. */
    @ExceptionHandler({DuplicateKeyException.class, ConcurrencyFailureException.class})
    ResponseEntity<ErrorResponse> handleCollision() {
        return handle(TrainerCreditException.busy());
    }
}
