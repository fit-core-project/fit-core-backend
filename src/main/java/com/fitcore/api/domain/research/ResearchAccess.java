package com.fitcore.api.domain.research;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.function.Supplier;

import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.global.auth.SandboxPrincipal;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 집계를 읽는 사람의 권한. 연구 열람 권한과 추가 인증(MFA)은 다른 모듈의 researchGuard 빈이 판단한다. 그 모듈 없이도
 * 빌드되도록 이름과 메서드로만 찾는다. 빈이 없거나, 모양이 다르거나, 실패하면 모두 거부한다. 소유자와 관리자도 예외가 없다.
 *
 * <p>회원 본인의 동의와 철회에는 쓰지 않는다. 쓰면 이 빈이 없을 때 철회까지 막힌다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class ResearchAccess {
    static final String GUARD_BEAN = "researchGuard";
    static final String GUARD_METHOD = "allowed";

    private final ApplicationContext context;

    /**
     * 읽기 전에 확인하고, 다 읽은 뒤 돌려주기 직전에 다시 확인한다. 그 사이 권한이 끝났으면 읽은 것을 버린다.
     * 가드의 트랜잭션이 여기의 것과 섞이지 않도록 트랜잭션 밖에서 불러야 한다.
     */
    <T> T read(String userId, Supplier<T> source) {
        require(userId);
        T result = source.get();
        require(userId);
        return result;
    }

    private void require(String userId) {
        if (!allowed(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    boolean allowed(String userId) {
        if (userId == null || SandboxPrincipal.active() || !context.containsBean(GUARD_BEAN)) {
            return false;
        }
        try {
            Object guard = context.getBean(GUARD_BEAN);
            // 가드가 공개되지 않은 클래스이거나 인터페이스 프록시여도 부를 수 있어야 한다.
            Method method = ClassUtils.getPubliclyAccessibleMethodIfPossible(
                guard.getClass().getMethod(GUARD_METHOD, String.class), guard.getClass());
            ReflectionUtils.makeAccessible(method);
            return Boolean.TRUE.equals(method.invoke(guard, userId));
        } catch (InvocationTargetException e) {
            log.warn("event=research_guard_failed type={}", e.getTargetException().getClass().getSimpleName());
        } catch (ReflectiveOperationException | RuntimeException e) {
            log.warn("event=research_guard_failed type={}", e.getClass().getSimpleName());
        }
        return false;
    }
}
