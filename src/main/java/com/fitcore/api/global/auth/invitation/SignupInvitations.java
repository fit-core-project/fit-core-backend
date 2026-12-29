package com.fitcore.api.global.auth.invitation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.springframework.beans.BeansException;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 새 계정에 꼭 필요한 초대를 초대 모듈의 signupInvitation 빈에 맡긴다. 그 모듈은 컴파일할 때 없을 수 있어 이름으로 찾는다.
 *
 * <p>빈이 없거나 모양이 다르면 가입을 막는다. 가입과 같은 트랜잭션에서 부르므로 가입이 실패하면 초대도 쓰지 않은 것이 된다.
 * 초대 코드는 로그에 남기지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SignupInvitations {
    static final String BEAN = "signupInvitation";
    private static final int MAX_LENGTH = 128;

    private final ApplicationContext context;

    private record Claim(Object bean, Method method) {
    }

    /** 앞뒤 공백을 뺀 초대 코드. 비어 있거나 너무 길면 거부한다. */
    public static String normalize(String code) {
        String value = code == null ? "" : code.strip();
        if (value.isEmpty()) {
            throw SignupInvitationException.required();
        }
        if (value.length() > MAX_LENGTH || value.chars().anyMatch(Character::isISOControl)) {
            throw SignupInvitationException.invalid();
        }
        return value;
    }

    /** 끝까지 진행해도 가입할 수 없는 상태면 메일을 보내거나 소셜 로그인을 시작하기 전에 알린다. */
    public void requireAvailable() {
        resolve();
    }

    /** 사용자 행을 넣은 다음 같은 트랜잭션에서 부른다. 거절되면 예외가 나가 가입 전체가 되돌아간다. */
    public void claim(String code, String userId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("The invitation must be claimed in the signup transaction.");
        }
        Claim claim = resolve();
        try {
            claim.method().invoke(claim.bean(), code, userId);
        } catch (InvocationTargetException e) {
            throw refusal(e.getCause());
        } catch (IllegalAccessException e) {
            throw unavailable("inaccessible");
        }
    }

    private Claim resolve() {
        try {
            Object bean = context.getBean(BEAN);
            Method method = bean.getClass().getMethod("claim", String.class, String.class);
            // 결과를 값으로 알리는 모양이면 거절을 놓칠 수 있어 쓰지 않는다.
            if (method.getReturnType() != void.class || !method.trySetAccessible()) {
                throw unavailable("signature");
            }
            return new Claim(bean, method);
        } catch (BeansException | NoSuchMethodException e) {
            throw unavailable("missing");
        }
    }

    private static RuntimeException refusal(Throwable cause) {
        if (cause instanceof Error error) {
            throw error;
        }
        if (cause instanceof ConcurrencyFailureException busy) {
            return busy;
        }
        boolean broken = cause instanceof TransactionException
            || cause instanceof DataAccessException && !(cause instanceof DataIntegrityViolationException);
        return broken ? unavailable("data_access") : SignupInvitationException.invalid();
    }

    private static SignupInvitationException unavailable(String reason) {
        log.error("event=signup_invitation_unavailable reason={}", reason);
        return SignupInvitationException.unavailable();
    }
}
