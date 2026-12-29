package com.fitcore.api.global.auth.email;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.fitcore.api.domain.trainer.account.OwnerLinkException;
import com.fitcore.api.global.auth.invitation.SignupInvitationException;
import com.fitcore.api.global.common.response.ErrorResponse;

/** GlobalExceptionHandler 의 Exception 처리(500)보다 먼저 적용되도록 순서를 앞에 둔다. */
@RestControllerAdvice(assignableTypes = {EmailAuthController.class, SocialSignupController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
class EmailAuthExceptionHandler {
    private static final String REVERSE_REQUIRED = "REVERSE_REQUIRED";

    @ExceptionHandler(EmailAuthException.class)
    ResponseEntity<ErrorResponse> handleRejected(EmailAuthException e) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(e.getStatus());
        if (e.getRetryAfter() > 0) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfter()));
        }
        return response.body(body(e.getStatus(), e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(SignupInvitationException.class)
    ResponseEntity<ErrorResponse> handleInvitation(SignupInvitationException e) {
        return ResponseEntity.status(e.getStatus()).body(body(e.getStatus(), e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(OwnerLinkException.class)
    ResponseEntity<ErrorResponse> handleLink(OwnerLinkException e) {
        String message = REVERSE_REQUIRED.equals(e.getCode())
            ? "이 이메일을 쓰는 계정을 유지해야 합니다. 이메일로 로그인한 뒤 지금 쓰는 소셜 로그인을 연결해 주세요."
            : e.getMessage();
        return ResponseEntity.status(e.getStatus()).body(body(e.getStatus(), e.getCode(), message));
    }

    /** 다른 요청과 겹쳐 잠그지 못했으면 바뀐 것이 없다. */
    @ExceptionHandler(ConcurrencyFailureException.class)
    ResponseEntity<ErrorResponse> handleLockFailure() {
        return handleRejected(EmailAuthException.busy());
    }

    private static ErrorResponse body(HttpStatus status, String code, String message) {
        return ErrorResponse.builder()
            .status(status.value())
            .error(status.name())
            .code(code)
            .message(message)
            .build();
    }
}
