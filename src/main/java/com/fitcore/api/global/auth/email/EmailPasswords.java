package com.fitcore.api.global.auth.email;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** 비밀번호 규칙과 해시. PasswordEncoder 빈으로 두면 Spring Security 의 다른 로그인 설정이 바뀌므로 여기서만 쓴다. */
@Component
class EmailPasswords {
    private static final int MIN_LENGTH = 10;
    /** bcrypt 는 72바이트까지만 본다. 잘라 쓰지 않고 거부한다. */
    private static final int MAX_BYTES = 72;
    private static final int STRENGTH = 12;

    /** 알고리즘 이름을 해시에 함께 두어 나중에 바꿀 수 있다. */
    private final PasswordEncoder encoder =
        new DelegatingPasswordEncoder("bcrypt", Map.of("bcrypt", new BCryptPasswordEncoder(STRENGTH)));
    /** 없는 계정도 같은 시간이 걸리게 비교할 값. */
    private final String unknown = encoder.encode(UUID.randomUUID().toString());

    void requireAcceptable(String password, String email) {
        if (password == null || password.codePointCount(0, password.length()) < MIN_LENGTH || tooLong(password)
            || password.codePoints().distinct().count() == 1 || password.strip().equalsIgnoreCase(email)) {
            throw EmailAuthException.passwordInvalid();
        }
    }

    String hash(String password) {
        return encoder.encode(password);
    }

    /** @param hash 계정이 없으면 null */
    boolean matches(String password, String hash) {
        boolean comparable = password != null && !password.isEmpty() && !tooLong(password);
        boolean same = encoder.matches(comparable ? password : "-", hash == null ? unknown : hash);
        return same && comparable && hash != null;
    }

    private static boolean tooLong(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
    }
}
