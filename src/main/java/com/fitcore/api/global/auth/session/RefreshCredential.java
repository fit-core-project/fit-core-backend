package com.fitcore.api.global.auth.session;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

import javax.crypto.Mac;

/**
 * 갱신 쿠키의 값. 세션 ID 16바이트와 256비트 비밀값을 이어 붙인 base64url 64글자다.
 *
 * <p>다음 값은 지금 값과 서버 키로만 계산한다. DB 에 원문이 없어도 동시에 온 탭들에 같은 값을 돌려줄 수 있고,
 * 키나 DB 만 가진 쪽은 계산하지 못한다. 세션 ID 가 들어 있어 오래된 값이 다시 와도 어느 세션인지 안다.
 */
final class RefreshCredential {
    static final String MAC_ALGORITHM = "HmacSHA256";
    private static final int ID_BYTES = 16;
    private static final int SECRET_BYTES = 32;
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{64}");
    /** 같은 키를 쓰는 JWT 서명과 용도를 나눈다. */
    private static final byte[] PURPOSE = "fitcore/refresh-credential/v1:".getBytes(StandardCharsets.US_ASCII);

    private final byte[] bytes;

    private RefreshCredential(byte[] bytes) {
        this.bytes = bytes;
    }

    static RefreshCredential create(SecureRandom random) {
        byte[] bytes = new byte[ID_BYTES + SECRET_BYTES];
        random.nextBytes(bytes);
        return new RefreshCredential(bytes);
    }

    static Optional<RefreshCredential> parse(String value) {
        return value != null && FORMAT.matcher(value).matches()
            ? Optional.of(new RefreshCredential(Base64.getUrlDecoder().decode(value))) : Optional.empty();
    }

    RefreshCredential next(Key key) {
        try {
            Mac mac = Mac.getInstance(MAC_ALGORITHM);
            mac.init(key);
            mac.update(PURPOSE);
            byte[] secret = mac.doFinal(bytes);
            return new RefreshCredential(
                ByteBuffer.allocate(bytes.length).put(bytes, 0, ID_BYTES).put(secret).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String sessionId() {
        return HexFormat.of().formatHex(Arrays.copyOf(bytes, ID_BYTES));
    }

    /** 쿠키로만 내보낸다. */
    String value() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    String hash() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean matches(String storedHash) {
        return storedHash != null && MessageDigest.isEqual(
            hash().getBytes(StandardCharsets.US_ASCII), storedHash.getBytes(StandardCharsets.US_ASCII));
    }
}
