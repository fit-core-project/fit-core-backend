package com.fitcore.api.domain.trainer.account;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 초대 토큰, 지정한 이메일, 인증 앱의 비밀 값을 저장할 수 있는 형태로 바꾼다. DB 만 봐서는 어느 것도 쓸 수 없다.
 *
 * <p>SandboxTokens 처럼 새 환경 변수 없이 jwt.secret 에서 용도마다 다른 키를 만든다. jwt.secret 을 바꾸면 등록한 인증 앱과
 * 아직 쓰지 않은 초대를 더 확인할 수 없으므로 소유자가 다시 초대해야 한다.
 */
@Component
class DelegationSecrets {
    private static final String MAC = "HmacSHA256";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int TOKEN_BYTES = 32;
    private static final int TOTP_SECRET_BYTES = 20;

    private final SecureRandom random = new SecureRandom();
    private final byte[] emailKey;
    private final SecretKeySpec sealingKey;

    DelegationSecrets(@Value("${jwt.secret}") String secret) {
        byte[] master = secret.getBytes(StandardCharsets.UTF_8);
        this.emailKey = mac(master, "fitcore/delegation/email/v1");
        this.sealingKey = new SecretKeySpec(mac(master, "fitcore/delegation/mfa/v1"), "AES");
    }

    String newToken() {
        return HexFormat.of().formatHex(bytes(TOKEN_BYTES));
    }

    byte[] newTotpSecret() {
        return bytes(TOTP_SECRET_BYTES);
    }

    /** 무작위 256비트라 추측할 수 없으므로 키 없는 해시로 충분하다. */
    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 이메일은 추측할 수 있으므로 키를 써야 한다. 대소문자와 앞뒤 공백은 구분하지 않는다. */
    String emailMac(String email) {
        return HexFormat.of().formatHex(mac(emailKey, email.strip().toLowerCase(Locale.ROOT)));
    }

    /** 다른 사용자의 행으로 옮겨 놓으면 열리지 않는다. */
    String seal(String userId, byte[] totpSecret) {
        byte[] nonce = bytes(NONCE_BYTES);
        try {
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, nonce, userId).doFinal(totpSecret);
            return Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return 지금의 서버 키로 열 수 없으면 비어 있다. */
    Optional<byte[]> open(String userId, String sealedSecret) {
        byte[] stored = Base64.getDecoder().decode(sealedSecret);
        ByteBuffer bytes = ByteBuffer.wrap(stored);
        byte[] nonce = new byte[NONCE_BYTES];
        bytes.get(nonce);
        byte[] sealed = new byte[bytes.remaining()];
        bytes.get(sealed);
        try {
            return Optional.of(cipher(Cipher.DECRYPT_MODE, nonce, userId).doFinal(sealed));
        } catch (GeneralSecurityException e) {
            return Optional.empty();
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String userId) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(mode, sealingKey, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(userId.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private byte[] bytes(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

    private static byte[] mac(byte[] key, String value) {
        try {
            Mac mac = Mac.getInstance(MAC);
            mac.init(new SecretKeySpec(key, MAC));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
