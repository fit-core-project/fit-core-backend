package com.fitcore.api.domain.trainer.link.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.link.request.InviteAcceptRequest;
import com.fitcore.api.domain.trainer.link.request.InviteCreateRequest;
import com.fitcore.api.domain.trainer.link.request.InvitePreviewRequest;
import com.fitcore.api.domain.trainer.link.response.InviteAcceptResponse;
import com.fitcore.api.domain.trainer.link.response.InviteCreatedResponse;
import com.fitcore.api.domain.trainer.link.response.InvitePreviewResponse;
import com.fitcore.api.domain.trainer.link.response.InviteResponse;
import com.fitcore.api.domain.trainer.link.response.TrainerLinkResponse;
import com.fitcore.api.domain.trainer.link.service.InviteRateLimitException;
import com.fitcore.api.domain.trainer.link.service.TrainerLinkService;
import com.fitcore.api.global.common.response.ErrorResponse;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Trainer Link API", description = "트레이너 루틴 초대와 회원 연결 API")
public class TrainerLinkController {
    private final TrainerLinkService trainerLinkService;

    /** Runs before every handler here, so error responses are covered too. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @PostMapping("/invites")
    @Operation(summary = "초대 코드 발급", description = "본인 저장 루틴의 24시간 일회용 코드를 발급합니다. 코드는 이 응답에서만 볼 수 있습니다.")
    public ResponseEntity<InviteCreatedResponse> createInvite(@RequestBody InviteCreateRequest request) {
        return ResponseEntity.ok(trainerLinkService.createInvite(request));
    }

    @GetMapping("/invites")
    @Operation(summary = "내 초대 목록 조회", description = "최근 100건을 최신순으로 조회합니다.")
    public ResponseEntity<List<InviteResponse>> getInvites() {
        return ResponseEntity.ok(trainerLinkService.getInvites());
    }

    @DeleteMapping("/invites/{inviteId}")
    @Operation(summary = "초대 회수")
    public ResponseEntity<Void> revokeInvite(@PathVariable String inviteId) {
        trainerLinkService.revokeInvite(inviteId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/invites/preview")
    @Operation(summary = "초대 루틴 미리보기", description = "해당 트레이너가 승인한 회원만 볼 수 있습니다.")
    public ResponseEntity<InvitePreviewResponse> previewInvite(@RequestBody InvitePreviewRequest request) {
        return ResponseEntity.ok(trainerLinkService.previewInvite(request));
    }

    @PostMapping("/invites/accept")
    @Operation(summary = "초대 수락", description = "이미 승인된 연결에서 루틴을 내 독립 사본으로 저장합니다. 새 연결은 만들지 않으며 회원 기록은 공유되지 않습니다.")
    public ResponseEntity<InviteAcceptResponse> acceptInvite(@RequestBody InviteAcceptRequest request) {
        return ResponseEntity.ok(trainerLinkService.acceptInvite(request));
    }

    @GetMapping("/links")
    @Operation(summary = "활성 연결 목록 조회")
    public ResponseEntity<List<TrainerLinkResponse>> getLinks() {
        return ResponseEntity.ok(trainerLinkService.getLinks());
    }

    @DeleteMapping("/links/{linkId}")
    @Operation(summary = "연결 해제")
    public ResponseEntity<Void> disconnect(@PathVariable String linkId) {
        trainerLinkService.disconnect(linkId);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(InviteRateLimitException.class)
    public ResponseEntity<ErrorResponse> handleRateLimit(InviteRateLimitException e) {
        HttpStatus status = HttpStatus.TOO_MANY_REQUESTS;
        return ResponseEntity.status(status)
            .header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()))
            .body(ErrorResponse.builder()
                .status(status.value())
                .error(status.name())
                .code("TRAINER_RATE_LIMIT")
                .message("잠시 후 다시 시도해 주세요.")
                .build());
    }
}
