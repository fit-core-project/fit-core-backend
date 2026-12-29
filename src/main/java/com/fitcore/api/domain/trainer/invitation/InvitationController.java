package com.fitcore.api.domain.trainer.invitation;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.invitation.InvitationViews.AcceptRequest;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.ApplicationQr;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.ClaimRequest;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Claimed;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.IssueRequest;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Issued;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Listed;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Pending;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Preview;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.PreviewRequest;

/** 코드는 접근 로그에 남지 않도록 항상 본문으로 받는다. preview 만 로그인 없이 부른다 (SecurityConfig 에 열어야 한다). */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/invitations")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Invitation API", description = "트레이너·회원 초대 링크와 회원 신청 QR")
public class InvitationController {
    private final InvitationService invitationService;

    /** 모든 핸들러보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @PostMapping("/preview")
    @Operation(summary = "초대 미리보기", description = "로그인하지 않아도 됩니다. 코드를 쓰지 않습니다.")
    public ResponseEntity<Preview> preview(@RequestBody PreviewRequest request) {
        return ResponseEntity.ok(invitationService.preview(request.code()));
    }

    // ---- 초대하는 사람 ----

    @PostMapping
    @Operation(summary = "일회용 초대 링크 발급",
        description = "TRAINER 는 소유자, MEMBER 는 트레이너와 소유자만 발급합니다. 7일 동안 쓸 수 있고 코드는 이 응답에서만 볼 수 있습니다.")
    public ResponseEntity<Issued> issue(@RequestBody IssueRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(invitationService.issue(request.kind()));
    }

    @GetMapping
    @Operation(summary = "내가 만든 초대 링크 목록", description = "최근 50건을 최신순으로 조회합니다.")
    public ResponseEntity<List<Listed>> list() {
        return ResponseEntity.ok(invitationService.list());
    }

    @DeleteMapping("/{invitationId}")
    @Operation(summary = "초대 링크 철회")
    public ResponseEntity<Void> revoke(@PathVariable String invitationId) {
        invitationService.revoke(invitationId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/application-qr")
    @Operation(summary = "내 회원 신청 QR")
    public ResponseEntity<ApplicationQr> applicationQr() {
        return ResponseEntity.ok(invitationService.applicationQr());
    }

    @PostMapping("/application-qr")
    @Operation(summary = "회원 신청 QR 새로 만들기", description = "이전 QR 은 다시 쓸 수 없습니다.")
    public ResponseEntity<ApplicationQr> replaceApplicationQr() {
        return ResponseEntity.status(HttpStatus.CREATED).body(invitationService.replaceApplicationQr());
    }

    @DeleteMapping("/application-qr")
    @Operation(summary = "회원 신청 QR 철회")
    public ResponseEntity<Void> revokeApplicationQr() {
        invitationService.revokeApplicationQr();
        return ResponseEntity.noContent().build();
    }

    // ---- 초대받은 사람 ----

    @PostMapping("/claim")
    @Operation(summary = "초대 사용", description = "TRAINER 는 역할을, MEMBER 는 연결을, APPLICATION 은 승인 대기 신청을 만듭니다.")
    public ResponseEntity<Claimed> claim(@RequestBody ClaimRequest request) {
        return ResponseEntity.ok(invitationService.claim(request.code(), request.serviceConsentVersion()));
    }

    @GetMapping("/pending")
    @Operation(summary = "가입하면서 쓴 회원 초대와 신청 QR 중 동의가 남은 것",
        description = "kind 는 MEMBER 또는 APPLICATION 이며, APPLICATION 의 expiresAt 은 null 입니다.")
    public ResponseEntity<List<Pending>> pending() {
        return ResponseEntity.ok(invitationService.pending());
    }

    @PostMapping("/{invitationId}/accept")
    @Operation(summary = "가입하면서 쓴 초대 마치기",
        description = "동의를 기록합니다. MEMBER 는 정원 안에서 연결하고, APPLICATION 은 트레이너가 승인해야 연결되는 신청만 만듭니다.")
    public ResponseEntity<Claimed> accept(@PathVariable String invitationId, @RequestBody AcceptRequest request) {
        return ResponseEntity.ok(invitationService.accept(invitationId, request.serviceConsentVersion()));
    }
}
