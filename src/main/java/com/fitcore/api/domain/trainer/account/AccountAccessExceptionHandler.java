package com.fitcore.api.domain.trainer.account;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.fitcore.api.global.common.response.ErrorResponse;

/** GlobalExceptionHandler 의 Exception 처리(500)보다 먼저 적용되도록 순서를 앞에 둔다. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AccountAccessExceptionHandler {

    @ExceptionHandler(AccountAccessException.class)
    public ResponseEntity<ErrorResponse> handle(AccountAccessException e) {
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }
}
