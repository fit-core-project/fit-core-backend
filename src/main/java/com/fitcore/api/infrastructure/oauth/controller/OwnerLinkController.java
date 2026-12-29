package com.fitcore.api.infrastructure.oauth.controller;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.OwnerLinkException;
import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.infrastructure.oauth.OwnerLinkSession;

/** 로그인한 본인의 소셜 로그인 연결·해제. 경로 이름은 예전 그대로지만 모든 활성 계정이 쓴다. */
@RestController
@RequestMapping("/api/v1/auth/owner-link")
@RequiredArgsConstructor
public class OwnerLinkController {
    private static final String TICKET = "ticket";

    private final OwnerLinkService ownerLinks;

    public record TicketResponse(String ticket) {
    }

    public record ConfirmRequest(String ticket) {
    }

    @GetMapping("/providers")
    public OwnerLinkService.Providers providers(Authentication authentication) {
        return ownerLinks.providers(authentication);
    }

    @PostMapping("/{provider}/start")
    public TicketResponse start(Authentication authentication, @PathVariable String provider) {
        return new TicketResponse(ownerLinks.start(authentication, provider));
    }

    /**
     * 최상위 폼 제출로만 부른다. 로그인 없이 열리므로 티켓을 확인하기 전에는 세션도 만들지 않는다.
     * 다른 사이트가 자기 티켓을 방문자의 브라우저로 열게 하는 요청은 허용하지 않은 Origin 이라 CORS 필터가 먼저 403 으로 끊는다.
     */
    @PostMapping(value = "/open", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> open(HttpServletRequest request) {
        String[] values = request.getParameterValues(TICKET);
        // 주소에 실린 티켓은 접근 로그에 남으므로 받지 않는다.
        boolean singleField = request.getQueryString() == null && request.getParameterMap().size() == 1
            && values != null && values.length == 1;
        OwnerLinkService.Opened opened = ownerLinks.open(singleField ? values[0] : null);
        OwnerLinkSession.start(request.getSession(), opened.marker());
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI.create(request.getContextPath() + "/oauth2/authorization/" + opened.provider()))
            .build();
    }

    @PostMapping(value = "/{provider}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(
        Authentication authentication, @PathVariable String provider, @RequestBody ConfirmRequest request) {
        ownerLinks.confirm(authentication, provider, request.ticket());
    }

    @DeleteMapping("/{provider}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unlink(Authentication authentication, @PathVariable String provider) {
        ownerLinks.unlink(authentication, provider);
    }

    @ExceptionHandler(OwnerLinkException.class)
    public ResponseEntity<ErrorResponse> handleRejected(OwnerLinkException e) {
        return error(e.getStatus(), e.getCode(), e.getMessage());
    }

    /** 다른 요청과 겹쳐 잠그지 못했으면 바뀐 것이 없다. */
    @ExceptionHandler(ConcurrencyFailureException.class)
    public ResponseEntity<ErrorResponse> handleLockFailure() {
        return error(HttpStatus.CONFLICT, "INVALID_STATE", "다른 요청과 겹쳐 처리하지 못했습니다. 다시 시도해 주세요.");
    }

    private static ResponseEntity<ErrorResponse> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(ErrorResponse.builder()
            .status(status.value())
            .error(status.name())
            .code(code)
            .message(message)
            .build());
    }
}
