package com.fitcore.api.global.error;

import lombok.extern.slf4j.Slf4j;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import java.util.stream.Collectors;

import com.fitcore.api.domain.program.exception.ProgramException;
import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.global.error.exception.BusinessException;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    // 1. 우리가 직접 만든 BusinessException 처리
    @ExceptionHandler(BusinessException.class)
    protected ResponseEntity<ErrorResponse> handleBusinessException(BusinessException e) {
        log.error("BusinessException: {}", e.getErrorCode().getMessage());
        ErrorCode errorCode = e.getErrorCode();

        return ResponseEntity
            .status(errorCode.getStatus())
            .body(ErrorResponse.of(errorCode));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    protected ResponseEntity<ErrorResponse> handleValidationException(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
            .map(error -> error.getField() + ": " + error.getDefaultMessage())
            .distinct()
            .collect(Collectors.joining(", "));
        ErrorResponse response = ErrorResponse.of(
            ErrorCode.INVALID_INPUT_VALUE,
            message.isBlank() ? ErrorCode.INVALID_INPUT_VALUE.getMessage() : message
        );
        return ResponseEntity.badRequest().body(response);
    }

    // @Valid on List<@Valid T> request bodies (e.g. POST /api/diet-logs) is method validation in
    // Spring 6.1+: report it as 400 with the element index ("[2] kcal: ...") instead of a 500.
    @ExceptionHandler(HandlerMethodValidationException.class)
    protected ResponseEntity<ErrorResponse> handleMethodValidationException(HandlerMethodValidationException e) {
        String message = e.getParameterValidationResults().stream()
            .flatMap(result -> result.getResolvableErrors().stream().map(error -> {
                String index = result.getContainerIndex() != null ? "[" + result.getContainerIndex() + "] " : "";
                String field = error instanceof org.springframework.validation.FieldError fieldError
                    ? fieldError.getField() + ": " : "";
                return index + field + error.getDefaultMessage();
            }))
            .distinct()
            .collect(Collectors.joining(", "));
        ErrorResponse response = ErrorResponse.of(
            ErrorCode.INVALID_INPUT_VALUE,
            message.isBlank() ? ErrorCode.INVALID_INPUT_VALUE.getMessage() : message
        );
        return ResponseEntity.badRequest().body(response);
    }

    @ExceptionHandler(ProgramException.class)
    protected ResponseEntity<ErrorResponse> handleProgramException(ProgramException e) {
        log.warn("event=program_error code={}", e.getCode());
        ErrorResponse response = ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build();
        return ResponseEntity.status(e.getStatus()).body(response);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
        MethodArgumentTypeMismatchException.class, MissingServletRequestPartException.class, MultipartException.class})
    protected ResponseEntity<ErrorResponse> handleMalformedRequest(Exception e) {
        return ResponseEntity.badRequest().body(ErrorResponse.of(ErrorCode.INVALID_INPUT_VALUE));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    protected ResponseEntity<ErrorResponse> handleUploadLimit(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(413).body(ErrorResponse.of(ErrorCode.PAYLOAD_TOO_LARGE));
    }

    // Spring MVC's standard 4xx errors must not leak details or turn into 500s.
    @ExceptionHandler(org.springframework.web.ErrorResponseException.class)
    protected ResponseEntity<ErrorResponse> handleResponseError(org.springframework.web.ErrorResponseException e) {
        return safeError(e.getStatusCode().value());
    }

    private ResponseEntity<ErrorResponse> safeError(int status) {
        return ResponseEntity.status(status).body(ErrorResponse.builder()
            .status(status).code("HTTP_" + status).error("HTTP_ERROR")
            .message("요청을 처리할 수 없습니다.").build());
    }

    @ExceptionHandler(Exception.class)
    protected ResponseEntity<ErrorResponse> handleException(Exception e) {
        if (e instanceof org.springframework.web.ErrorResponse error && error.getStatusCode().is4xxClientError()) {
            return safeError(error.getStatusCode().value());
        }
        log.error("event=unhandled_error type={}", e.getClass().getSimpleName());

        ErrorResponse response = ErrorResponse.builder()
            .status(HttpStatus.INTERNAL_SERVER_ERROR.value())
            .error(HttpStatus.INTERNAL_SERVER_ERROR.name())
            .code("SERVER_ERROR")
            .message("예상치 못한 오류가 발생했습니다.")
            .build();

        return new ResponseEntity<>(response, HttpStatus.INTERNAL_SERVER_ERROR);
    }
}
