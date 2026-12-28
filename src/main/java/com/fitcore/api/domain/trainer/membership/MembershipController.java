package com.fitcore.api.domain.trainer.membership;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 활성 연결 해제는 기존 DELETE /api/trainer/links/{linkId}, 관리자 정원 API 는 account 모듈에 있다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/members")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Trainer Membership API", description = "참여 코드, 회원 신청과 트레이너 승인 API")
public class MembershipController {
    private final MembershipService membershipService;

    /** 모든 핸들러보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    // ---- 트레이너 ----

    @GetMapping
    @Operation(summary = "내 회원 신청·승인 목록")
    public ResponseEntity<List<Membership>> members() {
        return ResponseEntity.ok(membershipService.members());
    }

    @GetMapping("/capacity")
    @Operation(summary = "내 정원 조회")
    public ResponseEntity<Capacity> capacity() {
        return ResponseEntity.ok(membershipService.capacity());
    }

    @PostMapping("/code")
    @Operation(summary = "참여 코드 발급", description = "24시간 일회용이며 이전 코드를 대신합니다. 코드는 이 응답에서만 볼 수 있습니다.")
    public ResponseEntity<MembershipCodeResponse> issueCode() {
        return ResponseEntity.ok(membershipService.issueCode());
    }

    @DeleteMapping("/code")
    @Operation(summary = "참여 코드 철회")
    public ResponseEntity<Void> revokeCode() {
        membershipService.revokeCode();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{applicationId}/approve")
    @Operation(summary = "신청 승인", description = "정원 안에서 연결을 만듭니다. 회원 기록은 공유되지 않습니다.")
    public ResponseEntity<Membership> approve(@PathVariable String applicationId) {
        return ResponseEntity.ok(membershipService.approve(applicationId));
    }

    @PostMapping("/{applicationId}/reject")
    @Operation(summary = "신청 거절")
    public ResponseEntity<Membership> reject(@PathVariable String applicationId) {
        return ResponseEntity.ok(membershipService.reject(applicationId));
    }

    // ---- 회원 ----

    @PostMapping("/applications")
    @Operation(summary = "참여 코드로 신청", description = "승인 대기 신청만 만듭니다. 연결은 트레이너가 승인해야 생깁니다.")
    public ResponseEntity<Membership> apply(@RequestBody MembershipApplyRequest request) {
        return ResponseEntity.ok(membershipService.apply(request));
    }

    @GetMapping("/applications")
    @Operation(summary = "내 신청 내역")
    public ResponseEntity<List<Membership>> applications() {
        return ResponseEntity.ok(membershipService.applications());
    }

    @DeleteMapping("/applications/{applicationId}")
    @Operation(summary = "대기 중인 신청 취소")
    public ResponseEntity<Void> cancel(@PathVariable String applicationId) {
        membershipService.cancel(applicationId);
        return ResponseEntity.noContent().build();
    }
}
