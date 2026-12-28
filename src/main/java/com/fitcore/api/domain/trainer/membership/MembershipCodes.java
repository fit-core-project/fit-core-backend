package com.fitcore.api.domain.trainer.membership;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 참여 코드. 형식은 루틴 초대 코드(V15 InviteCodes)와 같지만 저장하는 곳이 달라 서로 바꿔 쓸 수 없다.
 * Crockford Base32 16자(80비트 난수)라서 24시간 코드에는 키 없는 해시로 충분하다.
 */
final class MembershipCodes {
    static final int LENGTH = 16;
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int MAX_INPUT = 64;
    private static final SecureRandom RANDOM = new SecureRandom();

    private MembershipCodes() {
    }

    static String generate() {
        StringBuilder code = new StringBuilder(LENGTH);
        for (int i = 0; i < LENGTH; i++) {
            code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    /** 소문자, 공백, 하이픈과 헷갈리는 O·I·L 을 받아 준다. 형식이 틀린 코드는 어떤 것과도 일치하지 않을 뿐이다. */
    static String hash(String input) {
        if (input == null || input.isBlank() || input.length() > MAX_INPUT) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        String code = input.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT)
            .replace('O', '0').replace('I', '1').replace('L', '1');
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
