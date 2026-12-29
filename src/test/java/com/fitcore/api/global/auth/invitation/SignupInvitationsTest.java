package com.fitcore.api.global.auth.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class SignupInvitationsTest {
    private final GenericApplicationContext context = new GenericApplicationContext();
    private final SignupInvitations invitations = new SignupInvitations(context);

    /** 다른 패키지의 public 이 아닌 클래스여도 public 메서드면 부를 수 있다. */
    static class Module {
        private final List<String> claims = new ArrayList<>();
        private RuntimeException failure;

        public void claim(String code, String userId) {
            claims.add(code + "/" + userId);
            if (failure != null) {
                throw failure;
            }
        }
    }

    public static class AnswersWithAValue {
        public boolean claim(String code, String userId) {
            return false;
        }
    }

    public static class NotPublic {
        void claim(String code, String userId) {
        }
    }

    public static class OtherArguments {
        public void claim(String code) {
        }
    }

    @BeforeEach
    void insideATransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    @AfterEach
    void close() {
        TransactionSynchronizationManager.clear();
        context.close();
    }

    @Test
    void theModuleIsCalledByItsBeanName() {
        Module module = new Module();
        register("signupInvitation", module);
        invitations.requireAvailable();
        assertThat(module.claims).isEmpty();
        invitations.claim("code", "user");
        assertThat(module.claims).containsExactly("code/user");
    }

    static Stream<Object> unusable() {
        return Stream.of(new AnswersWithAValue(), new NotPublic(), new OtherArguments(), "text");
    }

    @ParameterizedTest
    @MethodSource("unusable")
    void aBeanOfAnotherShapeClosesSignup(Object bean) {
        register("signupInvitation", bean);
        assertRefused("INVITATION_UNAVAILABLE");
    }

    @Test
    void aMissingBeanClosesSignupEvenIfAnotherBeanLooksRight() {
        Module elsewhere = new Module();
        register("invitations", elsewhere);
        assertRefused("INVITATION_UNAVAILABLE");
        assertThat(elsewhere.claims).isEmpty();
    }

    static Stream<Arguments> refusals() {
        return Stream.of(Arguments.of(new IllegalArgumentException("secret"), "INVITATION_INVALID"),
            Arguments.of(new DuplicateKeyException("secret"), "INVITATION_INVALID"),
            Arguments.of(new DataAccessResourceFailureException("secret"), "INVITATION_UNAVAILABLE"),
            Arguments.of(new CannotCreateTransactionException("secret"), "INVITATION_UNAVAILABLE"));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void aRefusalIsReportedWithoutTheModulesOwnWords(RuntimeException failure, String code) {
        Module module = new Module();
        module.failure = failure;
        register("signupInvitation", module);
        assertThatThrownBy(() -> invitations.claim("secret", "user"))
            .isInstanceOfSatisfying(SignupInvitationException.class, e -> {
                assertThat(e.getCode()).isEqualTo(code);
                assertThat(e.getMessage()).doesNotContain("secret");
                assertThat(e.getCause()).isNull();
            });
    }

    @Test
    void aLockFailureStaysRetryable() {
        Module module = new Module();
        module.failure = new CannotAcquireLockException("synthetic");
        register("signupInvitation", module);
        assertThatThrownBy(() -> invitations.claim("code", "user")).isSameAs(module.failure);
    }

    @Test
    void anInvitationIsNeverClaimedOutsideTheSignupTransaction() {
        Module module = new Module();
        register("signupInvitation", module);
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertThatThrownBy(() -> invitations.claim("code", "user")).isInstanceOf(IllegalStateException.class);
        assertThat(module.claims).isEmpty();
    }

    private void register(String name, Object bean) {
        context.getBeanFactory().registerSingleton(name, bean);
        context.refresh();
    }

    private void assertRefused(String code) {
        for (Runnable call : List.<Runnable>of(invitations::requireAvailable, () -> invitations.claim("code", "user"))) {
            assertThatThrownBy(call::run).isInstanceOfSatisfying(SignupInvitationException.class,
                e -> assertThat(e.getCode()).isEqualTo(code));
        }
    }
}
