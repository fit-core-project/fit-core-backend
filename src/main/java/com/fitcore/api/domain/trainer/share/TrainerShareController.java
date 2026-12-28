package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentView;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.MemberShareView;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewView;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareDetail;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareView;
import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 기록 id 는 본문으로만 받는다. 경로에는 연결·공유 id 만 온다. 관리자용 조회는 없다. */
@RestController
@RequestMapping("/api/trainer/shares")
@RequiredArgsConstructor
public class TrainerShareController {
    private final TrainerShareService service;
    private final SecurityUtils securityUtils;

    // ---- 회원 ----

    @GetMapping("/links/{linkId}/consent")
    public ResponseEntity<ConsentView> consent(@PathVariable String linkId) {
        return privateOk(service.consent(me(), linkId));
    }

    @PutMapping("/links/{linkId}/consent")
    public ResponseEntity<ConsentView> grant(@PathVariable String linkId, @Valid @RequestBody ConsentRequest request) {
        return privateOk(service.grant(me(), linkId, request));
    }

    @DeleteMapping("/links/{linkId}/consent")
    public ResponseEntity<Void> withdraw(@PathVariable String linkId) {
        service.withdraw(me(), linkId);
        return noContent();
    }

    @GetMapping("/links/{linkId}")
    public ResponseEntity<List<MemberShareView>> mine(@PathVariable String linkId) {
        return privateOk(service.mine(me(), linkId));
    }

    @PostMapping("/preview")
    public ResponseEntity<PreviewView> preview(@Valid @RequestBody PreviewRequest request) {
        return privateOk(service.preview(me(), request));
    }

    @PostMapping
    public ResponseEntity<MemberShareView> create(@Valid @RequestBody CreateRequest request) {
        return privateOk(service.create(me(), request));
    }

    @DeleteMapping("/{shareId}")
    public ResponseEntity<Void> revoke(@PathVariable String shareId) {
        service.revoke(me(), shareId);
        return noContent();
    }

    // ---- 트레이너 ----

    @GetMapping("/received/{linkId}")
    public ResponseEntity<List<ReceivedShareView>> received(@PathVariable String linkId) {
        return privateOk(service.received(me(), linkId));
    }

    @GetMapping("/received/{linkId}/{shareId}")
    public ResponseEntity<ReceivedShareDetail> receivedOne(@PathVariable String linkId, @PathVariable String shareId) {
        return privateOk(service.receivedOne(me(), linkId, shareId));
    }

    @ExceptionHandler(ShareException.class)
    ResponseEntity<ErrorResponse> handle(ShareException e) {
        return ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    private String me() {
        return securityUtils.getCurrentUserId();
    }

    private static <T> ResponseEntity<T> privateOk(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
