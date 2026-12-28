package com.fitcore.api.domain.trainer.membership;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.fitcore.api.global.common.response.ErrorResponse;

/** 관리자 정원 API 도 같은 예외를 받으므로 컨트롤러가 아니라 공용 처리로 둔다. 기본 처리(500)보다 먼저 적용한다. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MembershipExceptionHandler {

    @ExceptionHandler(MembershipException.class)
    public ResponseEntity<ErrorResponse> handle(MembershipException e) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore());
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
