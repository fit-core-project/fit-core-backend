package com.fitcore.api.global.auth;

import lombok.Getter;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.oauth2.core.user.OAuth2User;

import com.fitcore.api.domain.user.entity.UserProfileEntity;

@Getter
public class PrincipalDetails implements UserDetails, OAuth2User {
    private static final Duration FRESH_LOGIN = Duration.ofMinutes(5);

    private final UserProfileEntity user; // 우리가 만든 엔티티
    private final Map<String, Object> attributes; // 소셜에서 받은 속성값
    private final String socialAccountId; // 이번 로그인에 쓴 social_accounts.id. 모르면 null
    private final Instant loginAt; // 서명을 확인한 토큰의 소셜 로그인 시각. 토큰 인증이 아니거나 알 수 없으면 null
    private final String loginId; // 소셜 로그인 직후 받은 토큰의 jti. 갱신한 토큰이거나 토큰 인증이 아니면 null
    private final long tokenEpoch; // 서명을 확인한 토큰의 권한 세대
    private final String loginKey; // 이 로그인의 login_id. loginId 와 달리 갱신한 토큰에도 있고 갱신해도 같다. 모르면 null

    // 일반 로그인용 생성자
    public PrincipalDetails(UserProfileEntity user) {
        this(user, null, null);
    }

    // 소셜 로그인용 생성자
    public PrincipalDetails(UserProfileEntity user, Map<String, Object> attributes) {
        this(user, attributes, null);
    }

    public PrincipalDetails(UserProfileEntity user, Map<String, Object> attributes, String socialAccountId) {
        this(user, attributes, socialAccountId, null);
    }

    public PrincipalDetails(
        UserProfileEntity user, Map<String, Object> attributes, String socialAccountId, Instant loginAt) {
        this(user, attributes, socialAccountId, loginAt, null, 0L);
    }

    public PrincipalDetails(
        UserProfileEntity user, Map<String, Object> attributes, String socialAccountId, Instant loginAt,
        String loginId, long tokenEpoch) {
        this(user, attributes, socialAccountId, loginAt, loginId, tokenEpoch, loginId);
    }

    /** 서명을 확인한 토큰의 값으로 TokenProvider 만 만든다. */
    public PrincipalDetails(
        UserProfileEntity user, Map<String, Object> attributes, String socialAccountId, Instant loginAt,
        String loginId, long tokenEpoch, String loginKey) {
        this.user = user;
        this.attributes = attributes;
        this.socialAccountId = socialAccountId;
        this.loginAt = loginAt;
        this.loginId = loginId;
        this.tokenEpoch = tokenEpoch;
        this.loginKey = loginKey;
    }

    /** 소셜 로그인한 지 5분이 지나지 않았는지. 로그인 시각을 모르거나 미래면 false. */
    public boolean hasFreshLogin() {
        Instant now = Instant.now();
        return loginAt != null && !loginAt.isAfter(now) && !loginAt.isBefore(now.minus(FRESH_LOGIN));
    }

    /**
     * OAuth2User 인터페이스 구현
     */
    @Override
    public Map<String, Object> getAttributes() {
        return attributes;
    }

    @Override
    public String getName() {
        return user.getEmail();
    }

    /**
     * UserDetails 인터페이스 구현 (권한 설정)
     * 기존 user_profiles.role 은 권한으로 쓰지 않는다. 관리자·트레이너 권한은 TrainerAccess 가 요청마다 판단한다.
     */
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return Collections.singletonList(new SimpleGrantedAuthority("ROLE_USER"));
    }

    @Override
    public String getPassword() {
        return null; // 소셜 로그인은 비밀번호가 필요 없음
    }

    @Override
    public String getUsername() {
        return user.getEmail();
    }

    // 계정 상태 관리 (모두 true로 설정해야 로그인이 가능함)
    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }
}
