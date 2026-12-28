package com.fitcore.api.domain.trainer.link.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 16 Crockford Base32 characters: 80 random bits, so an unkeyed hash is enough for a 24-hour code. */
final class InviteCodes {
    static final int LENGTH = 16;
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int MAX_INPUT = 64;
    private static final SecureRandom RANDOM = new SecureRandom();

    private InviteCodes() {
    }

    static String generate() {
        StringBuilder code = new StringBuilder(LENGTH);
        for (int i = 0; i < LENGTH; i++) {
            code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    /** Accepts lower case, spaces, hyphens and the look-alikes O, I and L. A malformed code simply matches nothing. */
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
