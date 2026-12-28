package com.fitcore.api.domain.trainer.account;

import lombok.extern.slf4j.Slf4j;

import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 소유자 관리자의 소셜 계정(provider + 고정 subject). 기본은 꺼짐.
 * 설정이 불완전하면 기동을 막지 않고 관리자 기능만 끈다. 설정 값은 로그에 남기지 않는다.
 */
@Slf4j
@Component
class MasterIdentity {
    private static final Set<String> PROVIDERS = Set.of("google", "kakao", "naver");

    private final boolean configured;
    private final String provider;
    private final String subject;

    MasterIdentity(
        @Value("${app.trainer.master.enabled:false}") boolean enabled,
        @Value("${app.trainer.master.provider:}") String provider,
        @Value("${app.trainer.master.subject:}") String subject) {
        this.provider = provider;
        this.subject = subject;
        // KakaoUserInfo 는 id 가 없으면 문자열 "null" 을 돌려주므로 식별자로 받지 않는다.
        boolean complete = PROVIDERS.contains(provider)
            && !subject.isBlank() && subject.equals(subject.strip()) && !"null".equals(subject);
        this.configured = enabled && complete;
        if (enabled && !complete) {
            log.warn("event=master_identity_ignored reason=incomplete_configuration");
        }
    }

    boolean configured() {
        return configured;
    }

    boolean matches(String provider, String subject) {
        return configured && this.provider.equals(provider) && this.subject.equals(subject);
    }

    String provider() {
        return provider;
    }

    String subject() {
        return subject;
    }
}
