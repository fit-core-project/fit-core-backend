package com.fitcore.api.domain.trainer.account;

import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 소유자 계정 통합 대상. 기본은 꺼짐. 관리자 설정(MasterIdentity)과는 무관하며 어떤 권한도 주지 않는다.
 *
 * <p>직접 확인한 provider:subject:userId 를 쉼표로 적는다. 통합을 받을 kakao 하나와 옮겨 올 google/naver 하나 또는 둘.
 * 공백·중복을 포함해 하나라도 잘못되면 기동을 막지 않고 기능 전체를 끈다. 설정 값은 로그에 남기지 않는다.
 */
@Slf4j
@Component
class OwnerLinkIdentities {
    static final String OWNER_PROVIDER = "kakao";
    /** 응답에 나가는 순서이기도 하다. */
    static final List<String> CANDIDATE_PROVIDERS = List.of("google", "naver");
    private static final Pattern VISIBLE_ASCII = Pattern.compile("[\\x21-\\x7E]+");

    private final Map<String, Identity> byProvider;

    record Identity(String provider, String subject, String userId) {
    }

    OwnerLinkIdentities(@Value("${app.trainer.owner-link.identities:}") String identities) {
        this.byProvider = parse(identities);
        if (!identities.isEmpty() && byProvider.isEmpty()) {
            log.warn("event=owner_link_config_invalid");
        }
    }

    Optional<Identity> owner() {
        return Optional.ofNullable(byProvider.get(OWNER_PROVIDER));
    }

    Optional<Identity> candidate(String provider) {
        return CANDIDATE_PROVIDERS.contains(provider) ? Optional.ofNullable(byProvider.get(provider)) : Optional.empty();
    }

    private static Map<String, Identity> parse(String identities) {
        Map<String, Identity> parsed = new HashMap<>();
        Set<String> userIds = new HashSet<>();
        for (String entry : identities.split(",", -1)) {
            String[] parts = entry.split(":", -1);
            if (parts.length != 3 || !validId(parts[1]) || !validId(parts[2])
                || !(OWNER_PROVIDER.equals(parts[0]) || CANDIDATE_PROVIDERS.contains(parts[0]))
                || parsed.put(parts[0], new Identity(parts[0], parts[1], parts[2])) != null
                || !userIds.add(parts[2])) {
                return Map.of();
            }
        }
        return parsed.containsKey(OWNER_PROVIDER) && parsed.size() >= 2 ? Map.copyOf(parsed) : Map.of();
    }

    /** KakaoUserInfo 는 id 가 없으면 문자열 "null" 을 돌려주므로 식별자로 받지 않는다. */
    private static boolean validId(String value) {
        return VISIBLE_ASCII.matcher(value).matches() && !"null".equals(value);
    }
}
