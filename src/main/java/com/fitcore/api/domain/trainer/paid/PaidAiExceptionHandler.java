package com.fitcore.api.domain.trainer.paid;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.fitcore.api.global.common.response.ErrorResponse;

/** GlobalExceptionHandler 의 Exception 처리(500)보다 먼저 적용되도록 순서를 앞에 둔다. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PaidAiExceptionHandler {

    @ExceptionHandler(PaidAiException.class)
    public ResponseEntity<ErrorResponse> handle(PaidAiException e) {
        var response = ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore());
        if (e.getRetryAfterSeconds() > 0) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()));
        }
        return response.body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }
}
