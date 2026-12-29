package com.fitcore.api.global.auth.jwt;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import jakarta.annotation.PostConstruct;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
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
    /**
     * 토큰을 갱신한 로그인 세션의 login_id. 갱신한 토큰에만 있으며 jti 와 달리 세션으로 바꿀 수 없다.
     * session_id 는 갱신 쿠키의 일부이고 그것만 알아도 세션을 끝낼 수 있으므로 토큰에 싣지 않는다.
     */
    static final String LOGIN_SESSION_CLAIM = "ls";
    /** 처음 소셜 로그인한 시각(초). 로그인 세션으로 갱신한 토큰에만 있다. */
    static final String LOGIN_TIME_CLAIM = "auth_time";

    public record AccessToken(String value, Duration validFor) {
    }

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

    // 2. 소셜 로그인 직후의 인증 정보로 토큰 생성. jti 가 있는 토큰만 로그인 세션으로 바꿀 수 있다.
    public String createToken(Authentication authentication, String profileImageUrl) {
        String authorities = authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .collect(Collectors.joining(","));

        long now = (new Date()).getTime();
        Date validity = new Date(now + this.tokenValidityInMilliseconds);

        var builder = Jwts.builder()
            .setId(UUID.randomUUID().toString())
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

    /**
     * 로그인 세션으로 새 토큰을 만든다. 로그인이 더는 유효하지 않으면 getAuthentication 과 같은 예외로 거부한다.
     * epoch 와 loginAt 은 로그인 당시 값이라, 그 뒤에 바뀐 권한을 얻거나 방금 로그인한 것으로 보이지 않는다.
     *
     * @param notAfter 세션이 끝나는 시각. 토큰도 이 시각을 넘기지 않는다.
     * @param loginId 세션의 login_id. 이 세션이 끝나면 토큰도 바로 거부된다.
     */
    public AccessToken renew(
        String userId, String socialAccountId, long epoch, Instant loginAt, Instant notAfter, String loginId) {
        UserProfileEntity user = userRepository.findById(userId)
            .orElseThrow(() -> new UsernameNotFoundException("사용자를 찾을 수 없습니다."));
        requireValidLogin(user, epoch, socialAccountId);

        Instant now = Instant.now();
        Instant fullTerm = now.plusMillis(tokenValidityInMilliseconds);
        Instant expiresAt = fullTerm.isBefore(notAfter) ? fullTerm : notAfter;
        PrincipalDetails login = new PrincipalDetails(user);
        String token = Jwts.builder()
            .setSubject(login.getName())
            .claim("auth", login.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).collect(Collectors.joining(",")))
            .claim("profileImage", user.getProfileImageUrl())
            .claim(USER_ID_CLAIM, user.getUserId())
            .claim(ACCESS_EPOCH_CLAIM, epoch)
            .claim(SOCIAL_ACCOUNT_CLAIM, socialAccountId)
            .claim(LOGIN_TIME_CLAIM, loginAt.getEpochSecond())
            .claim(LOGIN_SESSION_CLAIM, loginId)
            .signWith(key, SignatureAlgorithm.HS512)
            .setIssuedAt(Date.from(now))
            .setExpiration(Date.from(expiresAt))
            .compact();
        return new AccessToken(token, Duration.between(now, expiresAt));
    }

    // 3. 토큰을 받아 인증(Authentication) 객체 반환
    public Authentication getAuthentication(String token) {
        Claims claims = parse(token);

        // 1) 토큰에서 이메일 추출
        String email = claims.getSubject();

        // 2) DB에서 UserProfileEntity 조회
        // @SoftDelete로 탈퇴(삭제)한 사용자는 조회되지 않으므로, 만료 전 토큰이라도 여기서 거부된다.
        UserProfileEntity user = userRepository.findByEmail(email)
            .orElseThrow(() -> new UsernameNotFoundException("사용자를 찾을 수 없습니다."));

        // 모든 토큰은 발급 당시의 회원 ID가 있어야 하고 현재 계정과 같아야 한다 (탈퇴 후 재가입한 새 계정으로 넘어가지 않게).
        Object tokenUserId = claims.get(USER_ID_CLAIM);
        if (!(tokenUserId instanceof String id) || !id.equals(user.getUserId())) {
            throw new UsernameNotFoundException("토큰의 사용자가 현재 계정과 다릅니다.");
        }
        return authenticate(claims, user);
    }

    /** 서명과 만료만 확인한다. 로그인이 아직 유효한지는 보지 않는다. */
    Claims parse(String token) {
        return Jwts.parserBuilder().setSigningKey(key).build().parseClaimsJws(token).getBody();
    }

    /**
     * 토큰 없이 그 토큰의 로그인이 지금도 유효한지 getAuthentication 과 같은 조건으로 확인한다.
     * SandboxTokens 가 암호화해 둔 클레임으로만 부른다. 로그인 시각이 없으므로 방금 한 로그인으로 인정되지 않는다.
     */
    Authentication recheck(Claims login) {
        UserProfileEntity user = userRepository.findById(login.get(USER_ID_CLAIM, String.class))
            .orElseThrow(() -> new UsernameNotFoundException("사용자를 찾을 수 없습니다."));
        return authenticate(login, user);
    }

    private Authentication authenticate(Claims claims, UserProfileEntity user) {
        // 클레임이 없는 기존 토큰은 0 으로 보므로 역할·상태가 바뀐 적 없는 사용자의 로그인은 유지된다.
        long tokenEpoch = claims.get(ACCESS_EPOCH_CLAIM) instanceof Number epoch ? epoch.longValue() : 0L;
        Object tokenSocialAccountId = claims.get(SOCIAL_ACCOUNT_CLAIM);
        String socialAccountId = tokenSocialAccountId == null ? null : tokenSocialAccountId.toString();
        requireValidLogin(user, tokenEpoch, socialAccountId);
        requireLiveSession(claims, user.getUserId());

        // 3) PrincipalDetails 객체 생성 (우리가 만든 객체)
        String loginKey = claims.getId() == null ? claims.get(LOGIN_SESSION_CLAIM, String.class) : claims.getId();
        PrincipalDetails principalDetails = new PrincipalDetails(
            user, null, socialAccountId, loginAt(claims), claims.getId(), tokenEpoch, loginKey);

        // The signed role is never read back. Privileges are decided per request by TrainerAccess.
        return new UsernamePasswordAuthenticationToken(principalDetails, null, principalDetails.getAuthorities());
    }

    /** 토큰 인증과 로그인 세션 갱신이 함께 쓰는 조건. JwtFilter 가 이 예외를 401 로 바꾼다. */
    private void requireValidLogin(UserProfileEntity user, long epoch, String socialAccountId) {
        // 샌드박스의 합성 계정은 소유자의 로그인으로만 쓴다. 보통 토큰은 받지 않는다. SandboxTokens 는 다른 키로 서명한다.
        if (user.getStatus() != UserStatus.ACTIVE || user.getSandboxOwnerId() != null) {
            throw new UsernameNotFoundException("사용자를 찾을 수 없습니다.");
        }
        // 정지·복구·권한 취소 이전의 로그인을 거부한다.
        if (epoch < user.getMinTokenEpoch() || epoch > user.getAccessEpoch()) {
            throw new CredentialsExpiredException("계정 권한이 바뀌어 다시 로그인해야 합니다.");
        }
        // 연결을 해제했거나 다른 계정으로 옮긴 소셜 로그인은 역할과 상관없이 거부한다.
        // 클레임이 없는 기존 토큰은 어느 로그인인지 알 수 없어 유지하지만, 관리자 권한과 연결 변경은 받지 못한다.
        if (socialAccountId != null && !trainerAccess.linkedLogin(user.getUserId(), socialAccountId)) {
            throw new CredentialsExpiredException("더 이상 이 계정에 연결되지 않은 로그인입니다.");
        }
    }

    /**
     * 로그아웃 등으로 세션이 끝났으면 만료 전 토큰도 거부한다. 갱신한 토큰은 살아 있는 세션이 꼭 있어야 한다.
     * 로그인 직후의 토큰(jti)은 세션으로 바꾼 뒤에만 그 세션을 따르고, 세션이 없는 로그인과 예전 토큰은 그대로 유효하다.
     */
    private void requireLiveSession(Claims claims, String userId) {
        boolean renewed = claims.containsKey(LOGIN_SESSION_CLAIM);
        String jti = claims.getId();
        if (!renewed && jti == null) {
            return;
        }
        Object loginId = renewed ? claims.get(LOGIN_SESSION_CLAIM) : jti;
        boolean live = loginId instanceof String value && !(renewed && jti != null)
            && trainerAccess.loginSessionActive(userId, value).orElse(!renewed);
        if (!live) {
            // 없는 세션인지 끝난 세션인지 구분해 알리지 않는다.
            throw new CredentialsExpiredException("더 이상 유효하지 않은 로그인입니다.");
        }
    }

    /** 갱신한 토큰의 iat 는 로그인 시각이 아니다. */
    private static Instant loginAt(Claims claims) {
        if (claims.get(LOGIN_TIME_CLAIM) instanceof Number seconds) {
            return Instant.ofEpochSecond(seconds.longValue());
        }
        Date issuedAt = claims.getIssuedAt(); // 이 클레임이 생기기 전의 토큰은 null
        return issuedAt == null ? null : issuedAt.toInstant();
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
