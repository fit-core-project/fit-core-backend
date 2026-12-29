package com.fitcore.api.global.auth.email;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 로그인에 쓰는 이메일 주소의 한 가지 표기. ASCII 만 받고 소문자로 바꾼다.
 * DB collation 이 비슷한 글자를 같게 보아도 서로 다른 두 주소가 한 계정이 되지 않게 한다. 점이나 + 는 그대로 둔다.
 */
public final class EmailAddress {
    private static final int MAX_LENGTH = 254;
    private static final int MAX_LOCAL_LENGTH = 64;
    private static final String ATOM = "[a-z0-9!#$%&'*+/=?^_`{|}~-]+";
    /** CASE_INSENSITIVE 는 ASCII 에만 적용된다. 소문자로 바꾸면 ASCII 가 되는 다른 글자도 여기서 걸러진다. */
    private static final Pattern FORMAT = Pattern.compile(ATOM + "(?:\\." + ATOM + ")*"
        + "@(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]", Pattern.CASE_INSENSITIVE);

    private EmailAddress() {
    }

    public static Optional<String> normalize(String raw) {
        String value = raw == null ? "" : raw.strip();
        boolean valid = value.length() <= MAX_LENGTH && value.indexOf('@') <= MAX_LOCAL_LENGTH
            && FORMAT.matcher(value).matches();
        return valid ? Optional.of(value.toLowerCase(Locale.ROOT)) : Optional.empty();
    }

    static String require(String raw) {
        return normalize(raw).orElseThrow(EmailAuthException::emailInvalid);
    }
}
