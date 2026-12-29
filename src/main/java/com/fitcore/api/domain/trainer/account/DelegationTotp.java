package com.fitcore.api.domain.trainer.account;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.OptionalLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 인증 앱의 6자리 코드(RFC 6238, SHA-1, 30초). 널리 쓰는 앱이 모두 받는 기본값만 쓴다. */
final class DelegationTotp {
    static final int STEP_SECONDS = 30;
    private static final String ALGORITHM = "HmacSHA1";
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private DelegationTotp() {
    }

    /**
     * 시계 차이를 감안해 앞뒤 한 단계까지 받는다. 한 번 쓴 단계와 그 이전은 받지 않는다.
     *
     * @return 맞은 단계. 다음 확인 때 lastStep 으로 넘겨야 한다.
     */
    static OptionalLong verify(byte[] secret, String code, Instant now, long lastStep) {
        long current = now.getEpochSecond() / STEP_SECONDS;
        byte[] presented = code.getBytes(StandardCharsets.US_ASCII);
        for (long step = Math.max(current - 1, lastStep + 1); step <= current + 1; step++) {
            if (MessageDigest.isEqual(code(secret, step).getBytes(StandardCharsets.US_ASCII), presented)) {
                return OptionalLong.of(step);
            }
        }
        return OptionalLong.empty();
    }

    static String code(byte[] secret, long step) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
            int offset = hash[hash.length - 1] & 0x0F;
            int number = ByteBuffer.wrap(hash, offset, Integer.BYTES).getInt() & Integer.MAX_VALUE;
            return String.format(Locale.ROOT, "%06d", number % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 인증 앱에 직접 입력하는 표기. 길이가 5의 배수인 값만 받으므로 채움 문자가 없다. */
    static String base32(byte[] value) {
        if (value.length % 5 != 0) {
            throw new IllegalArgumentException("The length must be a multiple of 5.");
        }
        StringBuilder text = new StringBuilder(value.length / 5 * 8);
        for (int start = 0; start < value.length; start += 5) {
            long group = 0;
            for (int i = 0; i < 5; i++) {
                group = group << 8 | value[start + i] & 0xFF;
            }
            for (int shift = 35; shift >= 0; shift -= 5) {
                text.append(BASE32.charAt((int) (group >> shift & 31)));
            }
        }
        return text.toString();
    }
}
