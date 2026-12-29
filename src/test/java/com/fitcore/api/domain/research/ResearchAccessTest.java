package com.fitcore.api.domain.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.global.auth.SandboxPrincipal;

/** 다른 모듈이 등록할 researchGuard 를 실제 Spring 컨텍스트에서 이름과 메서드로만 찾는다. */
class ResearchAccessTest {
    private static final String USER = "reader";

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void deniesEveryoneWhileTheGuardIsAbsent() {
        ResearchAccess access = accessWith(null);

        assertThat(access.allowed(USER)).isFalse();
        assertForbidden(access);
    }

    static Stream<Arguments> guardsThatDoNotAllow() {
        return Stream.of(
            Arguments.of("denies", new Guard(false)),
            Arguments.of("throws", new ThrowingGuard()),
            Arguments.of("has no such method", new Object()),
            Arguments.of("takes another argument", new OtherArgument()),
            Arguments.of("is not public", new HiddenMethod()),
            Arguments.of("returns text", new TextResult()));
    }

    @ParameterizedTest(name = "a guard that {0}")
    @MethodSource("guardsThatDoNotAllow")
    void failsClosed(String name, Object guard) {
        ResearchAccess access = accessWith(guard);

        assertThat(access.allowed(USER)).isFalse();
        assertForbidden(access);
    }

    /** 다른 패키지의 공개되지 않은 클래스와 인터페이스 프록시도 부를 수 있어야 한다. */
    @Test
    void callsAPackagePrivateGuardAndAnInterfaceProxy() {
        assertThat(accessWith(new Guard(true)).allowed(USER)).isTrue();

        Object proxy = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PublicGuard.class},
            (self, method, arguments) -> USER.equals(arguments[0]));
        assertThat(accessWith(proxy).allowed(USER)).isTrue();
        assertThat(accessWith(proxy).allowed("someone-else")).isFalse();
    }

    @Test
    void asksTheGuardAgainAfterReadingAndDropsTheResultWhenItWasRevoked() {
        SequenceGuard guard = new SequenceGuard(true, false);
        AtomicBoolean read = new AtomicBoolean();

        assertThatThrownBy(() -> accessWith(guard).read(USER, () -> {
            read.set(true);
            return "aggregate";
        })).isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        assertThat(read).isTrue();
        assertThat(guard.askedFor).containsExactly(USER, USER);
    }

    /** 허용한 결과를 기억해 두면 권한을 거둔 뒤에도 열린다. */
    @Test
    void neverRemembersAnEarlierAnswer() {
        ResearchAccess access = accessWith(new SequenceGuard(true, true, false));

        assertThat(access.read(USER, () -> "aggregate")).isEqualTo("aggregate");
        assertForbidden(access);
    }

    @Test
    void deniesWithoutAUserAndInsideTheSandboxEvenIfTheGuardAllows() {
        ResearchAccess access = accessWith(new Guard(true));
        assertThat(access.allowed(null)).isFalse();

        SandboxPrincipal sandbox = new SandboxPrincipal(
            UserProfileEntity.builder().email("sandbox@fitcore.test").build(), "owner");
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(sandbox, null, sandbox.getAuthorities()));
        assertThat(access.allowed(USER)).isFalse();
    }

    private static void assertForbidden(ResearchAccess access) {
        assertThatThrownBy(() -> access.read(USER, () -> {
            throw new AssertionError("Nothing may be read without access.");
        })).isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    private static ResearchAccess accessWith(Object guard) {
        GenericApplicationContext context = new GenericApplicationContext();
        if (guard != null) {
            context.getBeanFactory().registerSingleton(ResearchAccess.GUARD_BEAN, guard);
        }
        context.refresh();
        return new ResearchAccess(context);
    }

    public interface PublicGuard {
        boolean allowed(String userId);
    }

    private static class Guard {
        private final boolean answer;

        Guard(boolean answer) {
            this.answer = answer;
        }

        @SuppressWarnings("unused")
        public boolean allowed(String userId) {
            return answer;
        }
    }

    private static class ThrowingGuard {
        @SuppressWarnings("unused")
        public boolean allowed(String userId) {
            throw new IllegalStateException("synthetic failure");
        }
    }

    private static class OtherArgument {
        @SuppressWarnings("unused")
        public boolean allowed(Long userId) {
            return true;
        }
    }

    private static class HiddenMethod {
        @SuppressWarnings("unused")
        boolean allowed(String userId) {
            return true;
        }
    }

    private static class TextResult {
        @SuppressWarnings("unused")
        public String allowed(String userId) {
            return "true";
        }
    }

    private static class SequenceGuard {
        private final List<String> askedFor = new ArrayList<>();
        private final Iterator<Boolean> answers;

        SequenceGuard(Boolean... answers) {
            this.answers = Arrays.asList(answers).iterator();
        }

        @SuppressWarnings("unused")
        public boolean allowed(String userId) {
            askedFor.add(userId);
            return answers.next();
        }
    }
}
