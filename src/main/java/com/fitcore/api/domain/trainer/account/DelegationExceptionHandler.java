package com.fitcore.api.domain.trainer.account;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.fitcore.api.global.common.response.ErrorResponse;

/** 개별 권한 API 두 컨트롤러에만 적용한다. GlobalExceptionHandler 의 Exception 처리(500)보다 먼저 적용되도록 앞에 둔다. */
@RestControllerAdvice(assignableTypes = {DelegationAdminController.class, DelegationController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DelegationExceptionHandler {

    @ExceptionHandler(DelegationException.class)
    public ResponseEntity<ErrorResponse> handle(DelegationException e) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(e.getStatus());
        if (e.getRetryAfterSeconds() != null) {
            response.header(HttpHeaders.RETRY_AFTER, e.getRetryAfterSeconds().toString());
        }
        return response.body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    /** 잠그지 못했거나 같은 초대를 동시에 만들었다. 모두 되돌려져 바뀐 것이 없다. 잠금 시간 초과를 QueryTimeout 으로 알리는 DB 도 있다. */
    @ExceptionHandler({ConcurrencyFailureException.class, QueryTimeoutException.class, DuplicateKeyException.class})
    public ResponseEntity<ErrorResponse> handleLockFailure() {
        return handle(DelegationException.busy());
    }
}
