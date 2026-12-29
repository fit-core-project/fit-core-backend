package com.fitcore.api.global.config;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;

@Configuration
public class RestClientConfig {
    /** AI 서버 루트 바로 아래에 있다. /api/ai 를 붙이지 않는다. */
    public static final String PAID_READINESS_PATH = "/internal/ai/paid-readiness";

    @Bean
    public HttpComponentsClientHttpRequestFactory aiRequestFactory(
        @Value("${ai.client.connect-timeout-seconds:3}") int connectSeconds,
        @Value("${ai.client.response-timeout-seconds:65}") int responseSeconds
    ) {
        // Account for pool wait and connection time inside FE deadlines (90s, 60s for STT).
        Timeout connect = Timeout.ofSeconds(Math.clamp(connectSeconds, 1, 5));
        int readSeconds = Math.clamp(responseSeconds, 1, 75);
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
            .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(connect)
                .setSocketTimeout(Timeout.ofSeconds(readSeconds)).build())
            .setMaxConnPerRoute(12)
            .build();
        var client = HttpClients.custom()
            .setConnectionManager(connections)
            .disableAutomaticRetries()
            .disableRedirectHandling()
            .disableCookieManagement()
            .build();
        var factory = new HttpComponentsClientHttpRequestFactory(client);
        factory.setHttpContextFactory((method, uri) -> {
            String path = uri.getPath();
            boolean quick = path.endsWith("/health") || path.endsWith(PAID_READINESS_PATH);
            int seconds = quick ? 2 : path.endsWith("/stt") ? Math.min(readSeconds, 45) : readSeconds;
            var context = HttpClientContext.create();
            context.setRequestConfig(RequestConfig.custom()
                .setConnectionRequestTimeout(quick ? Timeout.ofSeconds(1) : connect)
                .setResponseTimeout(Timeout.ofSeconds(seconds)).build());
            return context;
        });
        return factory;
    }

    @Bean
    public RestClient aiRestClient(@Value("${ai.server.url}") String url,
                                   HttpComponentsClientHttpRequestFactory aiRequestFactory,
                                   PaidAiInterceptor paidAiInterceptor) {
        return RestClient.builder().baseUrl(aiRoot(url) + "/api/ai").requestFactory(aiRequestFactory)
            .requestInterceptor(paidAiInterceptor).build();
    }

    /** 설정에 /api/ai 가 붙어 있든 아니든 AI 서버의 루트 주소. */
    public static String aiRoot(String url) {
        return url.strip().replaceFirst("(?i)(?:/+api/ai)+/*$", "").replaceFirst("/+$", "");
    }
}
