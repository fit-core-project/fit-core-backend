package com.fitcore.api.domain.trainer.membership;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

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

import com.fitcore.api.domain.trainer.membership.RelationshipContract.Relationship;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.RelationshipList;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.ResumeRequest;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.Transfer;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.TransferRequest;

/** 신청과 승인은 MembershipController 에 있다. 화면과의 약속은 CONTRACT29.md. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/relationships")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Trainer Relationship API", description = "트레이너 연결의 일시 중지, 재개, 종료와 변경 API")
public class RelationshipController {
    private final RelationshipService relationshipService;

    /** 모든 핸들러보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping
    @Operation(summary = "내 연결 목록", description = "끝난 연결도 나옵니다. 회원에게는 트레이너 변경 승인이 필요한 신청도 알려 줍니다.")
    public ResponseEntity<RelationshipList> list() {
        return ResponseEntity.ok(relationshipService.list());
    }

    @PostMapping("/{linkId}/pause")
    @Operation(summary = "연결 일시 중지", description = "공유와 코칭이 바로 막히고 트레이너의 자리가 비워집니다.")
    public ResponseEntity<Relationship> pause(@PathVariable String linkId) {
        return ResponseEntity.ok(relationshipService.pause(linkId));
    }

    @PostMapping("/{linkId}/resume")
    @Operation(summary = "연결 다시 시작", description = "회원만 안내를 확인하고 다시 시작합니다. 공유는 새로 동의해야 합니다.")
    public ResponseEntity<Relationship> resume(@PathVariable String linkId, @RequestBody ResumeRequest request) {
        return ResponseEntity.ok(relationshipService.resume(linkId, request));
    }

    @PostMapping("/{linkId}/end")
    @Operation(summary = "연결 종료", description = "되돌릴 수 없습니다. 회원이 직접 남긴 기록과 받은 루틴은 그대로 남습니다.")
    public ResponseEntity<Relationship> end(@PathVariable String linkId) {
        return ResponseEntity.ok(relationshipService.end(linkId));
    }

    @PostMapping("/transfers")
    @Operation(summary = "트레이너 변경 승인", description = "새 트레이너가 신청을 승인할 때 지금의 연결을 끝내도 된다고 회원이 승인합니다.")
    public ResponseEntity<Transfer> approveTransfer(@RequestBody TransferRequest request) {
        return ResponseEntity.ok(relationshipService.approveTransfer(request));
    }

    @DeleteMapping("/transfers/{applicationId}")
    @Operation(summary = "트레이너 변경 승인 철회", description = "새 트레이너가 승인하기 전까지 거둘 수 있습니다.")
    public ResponseEntity<Void> withdrawTransfer(@PathVariable String applicationId) {
        relationshipService.withdrawTransfer(applicationId);
        return ResponseEntity.noContent().build();
    }
}
