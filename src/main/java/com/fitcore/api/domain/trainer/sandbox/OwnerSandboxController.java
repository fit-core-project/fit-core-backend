package com.fitcore.api.domain.trainer.sandbox;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;

import java.io.IOException;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.response.ErrorResponse;

/**
 * 소유자 본인의 보통 로그인으로만. SecurityConfig 의 경로 규칙과 서비스가 각각 확인한다.
 * 요청 헤더로 고르는 방식에는 전환 API 가 필요 없다. 나가기는 어느 방식이든 헤더나 토큰을 버리는 것이다.
 */
@RestController
@RequestMapping("/api/v1/admin/sandbox")
@RequiredArgsConstructor
@Tag(name = "Owner Sandbox API", description = "소유자가 합성 트레이너·회원으로 앱을 써 보는 샌드박스")
public class OwnerSandboxController {
    private final OwnerSandboxService sandbox;
    private final OwnerSandboxEntry entry;
    private final OwnerSandboxSeedService seeding;

    public record ResetRequest(@NotNull @AssertTrue Boolean confirmed) {
    }

    /** enum 으로 받으면 숫자(순서)도 통하므로 글자로 받아 이름과 정확히 비교한다. */
    public record EnterRequest(@NotNull @Pattern(regexp = "TRAINER|MEMBER_([1-9]|10)") String persona) {
    }

    @GetMapping
    public SandboxState state(Authentication login) {
        return sandbox.state(login);
    }

    @PostMapping
    @Operation(summary = "샌드박스 만들기", description = "없는 합성 계정만 만듭니다. 이미 있는 계정과 기록은 바꾸지 않습니다.")
    public SandboxState create(Authentication login) {
        return sandbox.create(login);
    }

    @PostMapping("/reset")
    @Operation(summary = "샌드박스 초기화",
        description = "합성 계정의 기록만 지우고 처음 상태로 되돌립니다. AI 사용량과 금액은 되돌리지 않습니다.")
    public SandboxState reset(Authentication login, @Valid @RequestBody ResetRequest request) {
        return sandbox.reset(login);
    }

    @PostMapping("/enter")
    @Operation(summary = "합성 계정으로 전환",
        description = "최대 15분짜리 토큰을 줍니다. 갱신할 수 없고, 버리면 소유자로 돌아옵니다. 초기화하면 바로 끝납니다.")
    public ResponseEntity<OwnerSandboxEntry.Entered> enter(
        Authentication login, HttpServletRequest http, @Valid @RequestBody EnterRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            entry.enter(login, JwtFilter.bearerToken(http), SandboxPersona.valueOf(request.persona())));
    }

    @PostMapping("/seed")
    @Operation(summary = "코치 화면용 가상 자료 넣기",
        description = "처음 상태의 샌드박스에 한 번만 넣습니다. 이미 넣었으면 아무것도 바꾸지 않습니다. 요청 본문은 받지 않습니다.")
    public ResponseEntity<OwnerSandboxSeedService.Seeded> seed(Authentication login, HttpServletRequest http)
        throws IOException {
        if (hasPayload(http)) {
            throw SandboxException.seedPayload();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(seeding.seed(login));
    }

    /**
     * 보낸 계정이나 날짜가 쓰였다고 오해하지 않도록 무시하지 않고 거부한다. 길이를 알리지 않은 본문은 비어 있을 수도 있어 읽어
     * 봐야 안다. 파라미터를 먼저 보면 폼 본문이 거기서 다 읽히므로 나중에 본다.
     */
    private static boolean hasPayload(HttpServletRequest http) throws IOException {
        return http.getContentLengthLong() > 0 || http.getInputStream().read() != -1 || !http.getParameterMap().isEmpty();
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
