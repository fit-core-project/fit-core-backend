package com.fitcore.api.domain.trainer.sandbox;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.response.ErrorResponse;

/** 소유자 본인만. SecurityConfig 의 경로 규칙과 서비스가 각각 확인한다. 계정 전환은 요청 헤더로 하므로 여기에 없다. */
@RestController
@RequestMapping("/api/v1/admin/sandbox")
@RequiredArgsConstructor
@Tag(name = "Owner Sandbox API", description = "소유자가 합성 트레이너·회원으로 앱을 써 보는 샌드박스")
public class OwnerSandboxController {
    private final OwnerSandboxService sandbox;

    public record ResetRequest(@NotNull @AssertTrue Boolean confirmed) {
    }

    @GetMapping
    public SandboxState state(Authentication login) {
        return sandbox.state(login);
    }

    @PostMapping
    @Operation(summary = "샌드박스 만들기", description = "처음 한 번만 만들고, 이미 있으면 아무것도 바꾸지 않습니다.")
    public SandboxState create(Authentication login) {
        return sandbox.create(login);
    }

    @PostMapping("/reset")
    @Operation(summary = "샌드박스 초기화",
        description = "합성 계정의 기록만 지우고 처음 상태로 되돌립니다. AI 사용량과 금액은 되돌리지 않습니다.")
    public SandboxState reset(Authentication login, @Valid @RequestBody ResetRequest request) {
        return sandbox.reset(login);
    }

    @ExceptionHandler(SandboxException.class)
    public ResponseEntity<ErrorResponse> handleRefusal(SandboxException e) {
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    /** 잠그지 못했거나 교착의 희생자가 되면 모두 되돌려져 바뀐 것이 없다. 잠금 시간 초과를 QueryTimeout 으로 알리는 DB 도 있다. */
    @ExceptionHandler({ConcurrencyFailureException.class, QueryTimeoutException.class})
    public ResponseEntity<ErrorResponse> handleLockFailure() {
        return handleRefusal(SandboxException.busy());
    }
}
