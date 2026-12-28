package com.fitcore.api.global.config;

import com.fitcore.api.infrastructure.ai.AiRequestLimiter;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {
    private final AiRequestLimiter aiRequestLimiter;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(aiRequestLimiter).addPathPatterns("/api/ai/**", "/api/routines/generate");
    }
}
