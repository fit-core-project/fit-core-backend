package com.fitcore.api.domain.trainer.invitation;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.fitcore.api.global.common.response.ErrorResponse;

/** 가입 쪽 컨트롤러도 같은 예외를 받을 수 있어 공용 처리로 둔다. 기본 처리(500)보다 먼저 적용한다. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class InvitationExceptionHandler {

    @ExceptionHandler(InvitationException.class)
    public ResponseEntity<ErrorResponse> handle(InvitationException e) {
        return ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }
}
