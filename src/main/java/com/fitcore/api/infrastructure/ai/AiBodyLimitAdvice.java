package com.fitcore.api.infrastructure.ai;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import com.fitcore.api.domain.ai.controller.AiController;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

@ControllerAdvice
public class AiBodyLimitAdvice extends RequestBodyAdviceAdapter {
    private static final int MAX_BYTES = 128 * 1024;

    @Override
    public boolean supports(MethodParameter parameter, Type target, Class<? extends HttpMessageConverter<?>> converter) {
        return parameter.getContainingClass() == AiController.class || target == RoutineGenerateRequest.class;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage message, MethodParameter parameter, Type target,
                                           Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        // Check actual bytes too: chunked requests have no usable Content-Length.
        if (message.getHeaders().getContentLength() > MAX_BYTES) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE);
        }
        byte[] bytes = message.getBody().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE);
        }
        return new HttpInputMessage() {
            private final InputStream body = new ByteArrayInputStream(bytes);
            public InputStream getBody() { return body; }
            public HttpHeaders getHeaders() { return message.getHeaders(); }
        };
    }
}
