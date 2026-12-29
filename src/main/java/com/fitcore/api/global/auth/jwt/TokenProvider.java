package com.fitcore.api.global.auth.jwt;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import jakarta.annotation.PostConstruct;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.util.Date;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

@Component
public class TokenProvider {
    static final String USER_ID_CLAIM = "uid";
    static final String ACCESS_EPOCH_CLAIM = "aep";
    static final String SOCIAL_ACCOUNT_CLAIM = "sid";
    private final String secret;
    private final long tokenValidityInMilliseconds;
    private Key key; // 변환된 Key 객체 저장

    private final UserRepository userRepository;
    private final TrainerAccess trainerAccess;

    public TokenProvider(
        @Value("${jwt.secret}") String secret,
        @Value("${jwt.token-validity-in-seconds}") long tokenValidityInSeconds,
        UserRepository userRepository, TrainerAccess trainerAccess) {
        this.secret = secret;
        this.tokenValidityInMilliseconds = tokenValidityInSeconds * 1000;
        this.userRepository = userRepository;
        this.trainerAccess = trainerAccess;
    }

    // 1. 주입받은 secret 값을 Base64 Decode해서 Key 변수로 할당
    @PostConstruct
    public void init() {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.key = Keys.hmacShaKeyFor(keyBytes);
    }

    // 2. 인증 정보를 기반으로 토큰 생성
    public String createToken(Authentication authentication, String profileImageUrl) {
        String authorities = authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .collect(Collectors.joining(","));

        long now = (new Date()).getTime();
        Date validity = new Date(now + this.tokenValidityInMilliseconds);

        var builder = Jwts.builder()
            .setSubject(authentication.getName()) // 보통 email이 들어감
            .claim("auth", authorities)          // 권한 정보 (ROLE_USER 등)
            .claim("profileImage", profileImageUrl);

        // 탈퇴 후 같은 이메일로 재가입하면 예전 토큰이 새 계정으로 인증되지 않도록 userId를 함께 싣는다.
        if (authentication.getPrincipal() instanceof PrincipalDetails details && details.getUser() != null
            && details.getUser().getUserId() != null) {
            String userId = details.getUser().getUserId();
            builder.claim(USER_ID_CLAIM, userId);
            // 로그인 처리 중 epoch 가 바뀔 수 있으므로 엔티티가 아니라 DB 의 현재 값을 싣는다.
            long epoch = trainerAccess.epoch(userId);
            if (epoch != TrainerAccess.NO_EPOCH) {
                builder.claim(ACCESS_EPOCH_CLAIM, epoch);
            }
            if (details.getSocialAccountId() != null) {
                builder.claim(SOCIAL_ACCOUNT_CLAIM, details.getSocialAccountId());
            }
        }

        return builder
            .signWith(key, SignatureAlgorithm.HS512)
            .setIssuedAt(new Date(now)) // PrincipalDetails.hasFreshLogin() 의 근거
            .setExpiration(validity)
            .compact();
    }

    // 3. 토큰을 받아 인증(Authentication) 객체 반환
    public Authentication getAuthentication(String token) {
        Claims claims = Jwts.parserBuilder()
            .setSigningKey(key)
            .build()
            .parseClaimsJws(token)
            .getBody();

        // 1) 토큰에서 이메일 추출
        String email = claims.getSubject();

        // 2) DB에서 UserProfileEntity 조회
        // @SoftDelete로 탈퇴(삭제)한 사용자는 조회되지 않으므로, 만료 전 토큰이라도 여기서 거부된다.
        UserProfileEntity user = userRepository.findByEmail(email)
            .filter(account -> account.getStatus() == UserStatus.ACTIVE)
            // 샌드박스의 합성 계정은 소유자의 로그인으로만 쓴다. 이 계정의 토큰은 만들지도 받지도 않는다.
            .filter(account -> account.getSandboxOwnerId() == null)
            .orElseThrow(() -> new UsernameNotFoundException("사용자를 찾을 수 없습니다."));

        // 모든 토큰은 발급 당시의 회원 ID가 있어야 하고 현재 계정과 같아야 한다 (탈퇴 후 재가입한 새 계정으로 넘어가지 않게).
        Object tokenUserId = claims.get(USER_ID_CLAIM);
        if (!(tokenUserId instanceof String id) || !id.equals(user.getUserId())) {
            throw new UsernameNotFoundException("토큰의 사용자가 현재 계정과 다릅니다.");
        }

        // 정지·복구·권한 취소 이전에 발급된 토큰을 거부한다. JwtFilter 가 이 예외를 401 로 바꾼다.
        // 클레임이 없는 기존 토큰은 0 으로 보므로 역할·상태가 바뀐 적 없는 사용자의 로그인은 유지된다.
        long tokenEpoch = claims.get(ACCESS_EPOCH_CLAIM) instanceof Number epoch ? epoch.longValue() : 0L;
        if (tokenEpoch < user.getMinTokenEpoch() || tokenEpoch > user.getAccessEpoch()) {
            throw new CredentialsExpiredException("계정 권한이 바뀌어 다시 로그인해야 합니다.");
        }

        // 연결을 해제했거나 다른 계정으로 옮긴 소셜 로그인의 토큰은 역할과 상관없이 거부한다.
        // 클레임이 없는 기존 토큰은 어느 로그인인지 알 수 없어 유지하지만, 관리자 권한과 연결 변경은 받지 못한다.
        Object tokenSocialAccountId = claims.get(SOCIAL_ACCOUNT_CLAIM);
        String socialAccountId = tokenSocialAccountId == null ? null : tokenSocialAccountId.toString();
        if (socialAccountId != null && !trainerAccess.linkedLogin(user.getUserId(), socialAccountId)) {
            throw new CredentialsExpiredException("더 이상 이 계정에 연결되지 않은 로그인입니다.");
        }

        // 3) PrincipalDetails 객체 생성 (우리가 만든 객체)
        Date issuedAt = claims.getIssuedAt(); // 이 클레임이 생기기 전의 토큰은 null
        PrincipalDetails principalDetails = new PrincipalDetails(
            user, null, socialAccountId, issuedAt == null ? null : issuedAt.toInstant());

        // The signed role is never read back. Privileges are decided per request by TrainerAccess.
        return new UsernamePasswordAuthenticationToken(principalDetails, null, principalDetails.getAuthorities());
    }

    // 4. 토큰의 유효성 검증
    public boolean validateToken(String token) {
        try {
            Jwts.parserBuilder().setSigningKey(key).build().parseClaimsJws(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            // 서명·형식·인코딩이 잘못됐거나 만료된 토큰. 서명 없는 예전 데모 토큰도 여기서 걸러진다.
            return false;
        }
    }
}
