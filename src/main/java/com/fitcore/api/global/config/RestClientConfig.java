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
            boolean health = path.endsWith("/health");
            int seconds = health ? 2 : path.endsWith("/stt") ? Math.min(readSeconds, 45) : readSeconds;
            var context = HttpClientContext.create();
            context.setRequestConfig(RequestConfig.custom()
                .setConnectionRequestTimeout(health ? Timeout.ofSeconds(1) : connect)
                .setResponseTimeout(Timeout.ofSeconds(seconds)).build());
            return context;
        });
        return factory;
    }

    @Bean
    public RestClient aiRestClient(@Value("${ai.server.url}") String url,
                                   HttpComponentsClientHttpRequestFactory aiRequestFactory,
                                   PaidAiInterceptor paidAiInterceptor) {
        String base = url.strip().replaceFirst("(?i)(?:/+api/ai)+/*$", "").replaceFirst("/+$", "");
        return RestClient.builder().baseUrl(base + "/api/ai").requestFactory(aiRequestFactory)
            .requestInterceptor(paidAiInterceptor).build();
    }
}
