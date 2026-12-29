package com.fitcore.api.global.auth.jwt;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;

/**
 * 소유자가 샌드박스의 합성 계정으로 전환해 쓰는 짧은 액세스 토큰. 갱신할 수 없고 서버에 저장하지 않는다.
 *
 * <p>보통 토큰과 다른 키로 서명한다. 그래서 TokenProvider 는 이 토큰을, 여기서는 보통 토큰을 서명부터 거부한다.
 *
 * <p>요청마다 소유자의 로그인을 다시 확인하려면 어느 로그인인지 알아야 한다. 그 값은 브라우저가 읽을 수 없게 암호화해 싣는다.
 * 그대로 보이는 식별자는 합성 계정 자신의 uid 뿐이다.
 */
@Component
public class SandboxTokens {
    static final Duration LIFETIME = Duration.ofMinutes(15);
    static final String PERSONA_CLAIM = "sandbox";
    static final String OWNER_LOGIN_CLAIM = "ref";

    /** 소유자의 로그인을 다시 확인하는 데 필요한 클레임. 이 순서로 이어 붙여 암호화한다. 이메일이나 토큰 자체는 넣지 않는다. */
    private static final List<String> LOGIN_CLAIMS = List.of(TokenProvider.USER_ID_CLAIM,
        TokenProvider.SOCIAL_ACCOUNT_CLAIM, TokenProvider.ACCESS_EPOCH_CLAIM, TokenProvider.LOGIN_SESSION_CLAIM, Claims.ID);
    private static final String SEPARATOR = "|";

    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final TokenProvider tokens;
    private final Clock clock;
    private final SecretKey signingKey;
    private final SecretKey sealingKey;
    private final JwtParser parser;

    public record Issued(String value, Instant expiresAt) {
    }

    /**
     * @param owner 지금 다시 확인한 소유자의 로그인. 소유자 권한이 있는지와 아래 계정이 이 소유자의 것인지는 부른 쪽이 확인한다.
     * @param epoch 토큰을 만들 때 합성 계정의 access_epoch. 초기화하면 달라진다.
     */
    public record Opened(Authentication owner, SandboxPersona persona, String userId, long epoch) {
    }

    @Autowired
    public SandboxTokens(TokenProvider tokens, @Value("${jwt.secret}") String secret) {
        this(tokens, secret, Clock.systemUTC());
    }

    SandboxTokens(TokenProvider tokens, String secret, Clock clock) {
        this.tokens = tokens;
        this.clock = clock;
        this.signingKey = derive(secret, "HmacSHA512", "fitcore/sandbox-access/sign/v1", "HmacSHA512");
        this.sealingKey = derive(secret, "HmacSHA256", "fitcore/sandbox-access/seal/v1", "AES");
        this.parser = Jwts.parserBuilder().setSigningKey(signingKey)
            .setClock(() -> Date.from(clock.instant())).build();
    }

    /**
     * 15분과 소유자 토큰의 남은 시간 중 짧은 쪽까지만 쓸 수 있다.
     *
     * @param ownerToken 이 요청을 인증한 소유자의 토큰
     * @param persona 그 소유자의 합성 계정
     * @throws CredentialsExpiredException 그사이 만료됐거나 어느 로그인인지 알 수 없어 나중에 끝낼 수 없는 토큰
     */
    public Issued issue(String ownerToken, UserProfileEntity persona) {
        Claims login;
        try {
            login = tokens.parse(ownerToken);
        } catch (JwtException | IllegalArgumentException e) {
            throw new CredentialsExpiredException("소유자의 로그인이 만료되었습니다.");
        }
        if (login.get(TokenProvider.SOCIAL_ACCOUNT_CLAIM) == null
            || login.getId() == null && login.get(TokenProvider.LOGIN_SESSION_CLAIM) == null) {
            throw new CredentialsExpiredException("다시 로그인해야 합니다.");
        }
        if (!Objects.equals(login.get(TokenProvider.USER_ID_CLAIM), persona.getSandboxOwnerId())) {
            throw new IllegalArgumentException("The account is not in this owner's sandbox.");
        }

        Instant now = clock.instant();
        Instant fullTerm = now.plus(LIFETIME);
        Instant loginEnds = login.getExpiration().toInstant();
        // JWT 의 시각은 초 단위다. 응답의 만료 시각이 토큰의 exp 와 정확히 같게 한다.
        Instant expiresAt = (fullTerm.isBefore(loginEnds) ? fullTerm : loginEnds).truncatedTo(ChronoUnit.SECONDS);
        String token = Jwts.builder()
            .setSubject(persona.getUserId())
            .claim(TokenProvider.USER_ID_CLAIM, persona.getUserId())
            .claim(TokenProvider.ACCESS_EPOCH_CLAIM, persona.getAccessEpoch())
            .claim(PERSONA_CLAIM, persona.getSandboxPersona().name())
            .claim(OWNER_LOGIN_CLAIM, seal(login))
            .setIssuedAt(Date.from(now))
            .setExpiration(Date.from(expiresAt))
            .signWith(signingKey, SignatureAlgorithm.HS512)
            .compact();
        return new Issued(token, expiresAt);
    }

    /**
     * @return 이 서버가 만든 샌드박스 토큰이 아니면 비어 있다.
     * @throws org.springframework.security.core.AuthenticationException 만료됐거나 소유자의 로그인이 끝난 샌드박스 토큰
     */
    public Optional<Opened> open(String token) {
        Claims claims;
        try {
            claims = parser.parseClaimsJws(token).getBody();
        } catch (ExpiredJwtException e) { // 서명은 맞다.
            throw new CredentialsExpiredException("샌드박스 이용 시간이 끝났습니다.");
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }

        Claims login;
        SandboxPersona persona;
        try {
            login = unseal(claims.get(OWNER_LOGIN_CLAIM, String.class));
            persona = SandboxPersona.valueOf(claims.get(PERSONA_CLAIM, String.class));
        } catch (GeneralSecurityException | IllegalArgumentException e) { // 형식이 다른 버전의 서버가 만들었다.
            throw new CredentialsExpiredException("더 이상 쓸 수 없는 토큰입니다.");
        }
        return Optional.of(new Opened(tokens.recheck(login), persona,
            claims.get(TokenProvider.USER_ID_CLAIM, String.class),
            claims.get(TokenProvider.ACCESS_EPOCH_CLAIM, Long.class)));
    }

    private String seal(Claims login) {
        String plain = LOGIN_CLAIMS.stream().map(name -> Objects.toString(login.get(name), ""))
            .collect(Collectors.joining(SEPARATOR));
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Claims unseal(String value) throws GeneralSecurityException {
        ByteBuffer bytes = ByteBuffer.wrap(Base64.getUrlDecoder().decode(value));
        byte[] nonce = new byte[NONCE_BYTES];
        bytes.get(nonce);
        byte[] sealed = new byte[bytes.remaining()];
        bytes.get(sealed);
        String[] values = new String(cipher(Cipher.DECRYPT_MODE, nonce).doFinal(sealed), StandardCharsets.UTF_8)
            .split("\\" + SEPARATOR, -1);
        if (values.length != LOGIN_CLAIMS.size()) {
            throw new IllegalArgumentException("Unknown login format.");
        }

        Claims login = Jwts.claims();
        for (int i = 0; i < values.length; i++) {
            String name = LOGIN_CLAIMS.get(i);
            if (!values[i].isEmpty()) {
                login.put(name, TokenProvider.ACCESS_EPOCH_CLAIM.equals(name) ? Long.valueOf(values[i]) : values[i]);
            }
        }
        return login;
    }

    private Cipher cipher(int mode, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(mode, sealingKey, new GCMParameterSpec(TAG_BITS, nonce));
        return cipher;
    }

    /** 새 환경 변수 없이 jwt.secret 에서 용도마다 다른 키를 만든다. */
    private static SecretKey derive(String secret, String mac, String purpose, String keyAlgorithm) {
        try {
            Mac derivation = Mac.getInstance(mac);
            derivation.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), mac));
            return new SecretKeySpec(derivation.doFinal(purpose.getBytes(StandardCharsets.US_ASCII)), keyAlgorithm);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
