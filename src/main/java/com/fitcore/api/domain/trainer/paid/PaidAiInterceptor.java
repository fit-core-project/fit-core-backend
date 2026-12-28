package com.fitcore.api.domain.trainer.paid;

import lombok.RequiredArgsConstructor;

import java.io.IOException;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;

/**
 * AI 서버로 나가는 모든 요청에 걸린다. 어느 컨트롤러나 서비스에서 부르든 여기서 허가와 예약을 거쳐야 전송된다.
 * 상태 확인(GET /api/ai/health)만 예외이며, 새 경로는 따로 등록하지 않아도 막힌다.
 */
@Component
@RequiredArgsConstructor
public class PaidAiInterceptor implements ClientHttpRequestInterceptor {
    public static final String INTERNAL_TOKEN_HEADER = "X-Fitcore-Internal-Token";

    private final PaidAiGate gate;

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
        throws IOException {
        if (!isHealthCheck(request)) {
            request.getHeaders().set(INTERNAL_TOKEN_HEADER, gate.reserveCall());
        }
        return execution.execute(request, body);
    }

    private static boolean isHealthCheck(HttpRequest request) {
        return HttpMethod.GET.equals(request.getMethod()) && request.getURI().getPath().endsWith("/api/ai/health");
    }
}
