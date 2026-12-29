package com.fitcore.api.domain.trainer.account;

import lombok.extern.slf4j.Slf4j;

import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 단 한 명인 소유자 관리자의 기준 카카오 계정. 기본은 꺼짐.
 * 사용자 id 는 설정하지 않는다. 데이터를 초기화해도 같은 카카오 계정으로 로그인한 사용자가 소유자가 된다.
 * 설정이 잘못되면 기동을 막지 않고 관리자 기능만 끈다. 설정 값은 로그에 남기지 않는다.
 */
@Slf4j
@Component
class MasterIdentity {
    static final String PROVIDER = "kakao";
    /** 공백과 보이지 않는 문자는 다듬지 않고 거부한다. */
    private static final Pattern VISIBLE_ASCII = Pattern.compile("[\\x21-\\x7E]+");

    /** 꺼져 있으면 null. */
    private final String subject;

    @Autowired
    MasterIdentity(
        @Value("${app.trainer.master.enabled:false}") boolean enabled,
        @Value("${app.trainer.master.provider:}") String provider,
        @Value("${app.trainer.master.subject:}") String subject) {
        // KakaoUserInfo 는 id 가 없으면 문자열 "null" 을 돌려주므로 식별자로 받지 않는다.
        boolean valid = PROVIDER.equals(provider)
            && VISIBLE_ASCII.matcher(subject).matches() && !"null".equals(subject);
        this.subject = enabled && valid ? subject : null;
        if (enabled && !valid) {
            log.warn("event=master_identity_ignored reason=invalid_configuration");
        }
    }

    /** 없어진 identities 설정을 아직 넘기는 OwnerLink 쪽 코드용. 그쪽이 위 생성자로 옮기면 지운다. */
    MasterIdentity(boolean enabled, String provider, String subject, String removedIdentities) {
        this(enabled && removedIdentities.isEmpty(), provider, subject);
    }

    boolean configured() {
        return subject != null;
    }

    /** 기준 카카오 계정의 고유 ID. 꺼져 있으면 비어 있다. */
    Optional<String> subject() {
        return Optional.ofNullable(subject);
    }

    boolean matches(String provider, String candidate) {
        return configured() && PROVIDER.equals(provider) && subject.equals(candidate);
    }

    /** 사용자를 고정하는 설정은 없어졌다. OwnerLinkService 가 아직 부르므로 남겨 둔다. */
    boolean userBound() {
        return false;
    }
}
