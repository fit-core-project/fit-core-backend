package com.fitcore.api.domain.trainer.cost;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** AI 서버와 나누는 HMAC-SHA256. 요청과 응답의 접두사가 달라 요청 서명을 승인 응답으로 되돌려 쓸 수 없다. */
final class PrivateDispatchMac {
    private static final String ALGORITHM = "HmacSHA256";
    private static final byte[] REQUEST = "fitcore-dispatch-v1:".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] APPROVAL = "fitcore-approved-v1:".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern USABLE_KEY = Pattern.compile("[\\x21-\\x7E]{32,256}");
    private static final Pattern MAC_TEXT = Pattern.compile("[0-9a-f]{64}");

    private final SecretKeySpec key;

    /** 쓸 수 없는 키면 값을 담지 않은 예외를 낸다. */
    PrivateDispatchMac(String key) {
        if (key == null || !USABLE_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("private dispatch key");
        }
        this.key = new SecretKeySpec(key.getBytes(StandardCharsets.US_ASCII), ALGORITHM);
    }

    boolean signed(byte[] body, String mac) {
        return mac != null && MAC_TEXT.matcher(mac).matches()
            && MessageDigest.isEqual(sign(REQUEST, body), HexFormat.of().parseHex(mac));
    }

    /** 받은 본문 바이트를 그대로 묶는다. nonce 가 들어 있어 다른 요청의 승인으로 쓸 수 없다. */
    String approval(byte[] body) {
        return HexFormat.of().formatHex(sign(APPROVAL, body));
    }

    private byte[] sign(byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            mac.update(prefix);
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("private dispatch mac");
        }
    }
}
