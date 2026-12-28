package com.fitcore.api.domain.trainer.challenge;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** 그룹 별칭과 한 줄 소개의 정규화와 검사. */
final class ChallengeText {
    static final int ALIAS_MIN = 2;
    static final int ALIAS_MAX = 12;
    static final int INTRO_MAX = 40;

    /** value 는 화면에 보이는 값, key 는 그룹 안 중복을 막는 값. */
    record Alias(String value, String key) {
    }

    // 글자를 좁혀 보이지 않는 문자와 다른 문자 체계의 닮은꼴 글자를 막는다.
    private static final Pattern ALIAS = Pattern.compile("[가-힣A-Za-z0-9]+(?:[ _-][가-힣A-Za-z0-9]+)*");
    private static final Pattern CONTACT =
        Pattern.compile("@|https?:|www\\.|(?:\\d[\\s._-]*){7,}", Pattern.CASE_INSENSITIVE);

    private ChallengeText() {
    }

    static Alias alias(String raw) {
        String value = normalize(raw, Normalizer.Form.NFKC);
        if (value.length() < ALIAS_MIN || value.length() > ALIAS_MAX
            || !ALIAS.matcher(value).matches() || CONTACT.matcher(value).find()) {
            throw ChallengeException.badRequest("CHALLENGE_ALIAS_INVALID",
                "별칭은 연락처 없이 한글, 영문, 숫자 2~12자로 정해 주세요.");
        }
        return new Alias(value, key(value));
    }

    static String intro(String raw) {
        if (raw == null) {
            return null;
        }
        // NFKC 로 저장하면 ㅋㅋ 같은 낱자모가 깨진다. 저장은 NFC, 연락처 검사는 전각 숫자까지 펴는 NFKC 로 한다.
        String value = normalize(raw, Normalizer.Form.NFC);
        if (value.isEmpty()) {
            return null;
        }
        if (value.codePointCount(0, value.length()) > INTRO_MAX
            || CONTACT.matcher(normalize(raw, Normalizer.Form.NFKC)).find()
            || value.codePoints().anyMatch(ChallengeText::isInvisible)) {
            throw ChallengeException.badRequest("CHALLENGE_INTRO_INVALID",
                "소개는 연락처와 링크 없이 40자 안으로 적어 주세요.");
        }
        return value;
    }

    /** 계정 실명이 별칭이나 소개에 그대로 들어 있는지. 두 글자 이름은 일반 단어와 겹치므로 완전히 같을 때만 막는다. */
    static boolean revealsName(String text, String accountName) {
        if (text == null || accountName == null) {
            return false;
        }
        String name = key(accountName);
        String target = key(text);
        return name.length() >= 3 ? target.contains(name) : name.length() == 2 && target.equals(name);
    }

    private static String key(String value) {
        return normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[ _-]", "");
    }

    private static String normalize(String raw, Normalizer.Form form) {
        return Normalizer.normalize(raw, form).strip().replaceAll("\\s+", " ");
    }

    private static boolean isInvisible(int codePoint) {
        return switch (Character.getType(codePoint)) {
            case Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE,
                 Character.UNASSIGNED, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }
}
