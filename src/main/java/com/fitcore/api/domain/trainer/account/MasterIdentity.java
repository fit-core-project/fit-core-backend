package com.fitcore.api.domain.trainer.account;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 소유자 관리자의 소셜 계정. 기본은 꺼짐. 아래 두 방식 중 하나만 쓴다.
 * <ul>
 *   <li>기존: provider + subject 하나. 사용자는 고정하지 않는다.</li>
 *   <li>identities: 직접 확인한 provider:subject:userId 를 쉼표로 최대 3개. 적힌 사용자에게 이미 연결된 행만 인정한다.</li>
 * </ul>
 * 설정이 불완전하거나 하나라도 잘못되면 기동을 막지 않고 관리자 기능 전체를 끈다. 설정 값은 로그에 남기지 않는다.
 */
@Slf4j
@Component
class MasterIdentity {
    private static final Set<String> PROVIDERS = Set.of("google", "kakao", "naver");
    private static final int MAX_OWNERS = 3;
    /** 공백과 보이지 않는 문자는 다듬지 않고 거부한다. */
    private static final Pattern VISIBLE_ASCII = Pattern.compile("[\\x21-\\x7E]+");

    private final boolean userBound;
    private final List<Owner> owners;

    /** userId 가 null 이면 사용자를 고정하지 않는 기존 설정이다. */
    record Owner(String provider, String subject, String userId) {
        boolean allows(String candidateUserId) {
            return userId == null || userId.equals(candidateUserId);
        }
    }

    MasterIdentity(
        @Value("${app.trainer.master.enabled:false}") boolean enabled,
        @Value("${app.trainer.master.provider:}") String provider,
        @Value("${app.trainer.master.subject:}") String subject,
        @Value("${app.trainer.master.identities:}") String identities) {
        this.userBound = !identities.isEmpty();
        List<Owner> parsed;
        if (!userBound) {
            parsed = parseLegacy(provider, subject);
        } else if (provider.isEmpty() && subject.isEmpty()) {
            parsed = parseIdentities(identities);
        } else {
            parsed = List.of(); // 두 방식을 함께 적으면 어느 쪽이 의도인지 알 수 없다.
        }
        this.owners = enabled ? parsed : List.of();
        if (enabled && parsed.isEmpty()) {
            log.warn("event=master_identity_ignored reason={}",
                userBound ? "invalid_identities" : "incomplete_configuration");
        }
    }

    boolean configured() {
        return !owners.isEmpty();
    }

    List<Owner> owners() {
        return owners;
    }

    /** 사용자까지 고정한 identities 설정인지. */
    boolean userBound() {
        return userBound;
    }

    /** 소유자 식별자인지만 본다. 권한을 줄 때는 사용자까지 확인하는 아래 메서드를 쓴다. */
    boolean matches(String provider, String subject) {
        return owners.stream().anyMatch(owner -> owner.provider().equals(provider) && owner.subject().equals(subject));
    }

    boolean matches(String provider, String subject, String userId) {
        return owners.stream().anyMatch(owner -> owner.provider().equals(provider) && owner.subject().equals(subject)
            && owner.allows(userId));
    }

    /** identities 에 적힌 사용자인지. 기존 설정에서는 항상 false. */
    boolean lists(String userId) {
        return owners.stream().anyMatch(owner -> owner.userId() != null && owner.userId().equals(userId));
    }

    private static List<Owner> parseLegacy(String provider, String subject) {
        // KakaoUserInfo 는 id 가 없으면 문자열 "null" 을 돌려주므로 식별자로 받지 않는다.
        boolean complete = PROVIDERS.contains(provider)
            && !subject.isBlank() && subject.equals(subject.strip()) && !"null".equals(subject);
        return complete ? List.of(new Owner(provider, subject, null)) : List.of();
    }

    /** 하나라도 잘못되면 나머지도 쓰지 않는다. */
    private static List<Owner> parseIdentities(String identities) {
        String[] entries = identities.split(",", -1);
        if (entries.length > MAX_OWNERS) {
            return List.of();
        }
        List<Owner> parsed = new ArrayList<>();
        Set<List<String>> seen = new HashSet<>();
        for (String entry : entries) {
            String[] parts = entry.split(":", -1);
            if (parts.length != 3 || !PROVIDERS.contains(parts[0]) || !validId(parts[1]) || !validId(parts[2])
                || !seen.add(List.of(parts[0], parts[1]))) {
                return List.of();
            }
            parsed.add(new Owner(parts[0], parts[1], parts[2]));
        }
        return List.copyOf(parsed);
    }

    private static boolean validId(String value) {
        return VISIBLE_ASCII.matcher(value).matches() && !"null".equals(value);
    }
}
