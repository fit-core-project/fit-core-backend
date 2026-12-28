package com.fitcore.api.domain.trainer.sessions;

import java.sql.SQLException;
import java.util.function.Supplier;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * PT 횟수 쓰기가 JDBC 로 행을 잠그는 문장만 감싼다. MariaDB 는 잠금 대기 시간 초과를 "일반 오류"인 HY000 으로 알려 Spring 이
 * 분류하지 못하므로, 그 한 가지만 JPA 로 잠글 때와 같은 잠금 실패로 바꾼다. 나머지 예외는 그대로 나간다.
 *
 * <p>삼키지 않고 다시 던져야 한다. MariaDB 는 이때 기본적으로 그 문장만 되돌리므로, 먼저 얻은 잠금은 부르는 쪽 트랜잭션이
 * 롤백돼야 풀린다.
 */
public final class PtSessionLocks {
    private static final int LOCK_WAIT_TIMEOUT = 1205;
    private static final String GENERAL_ERROR = "HY000";

    private PtSessionLocks() {
    }

    public static <T> T acquire(Supplier<T> lock) {
        try {
            return lock.get();
        } catch (UncategorizedSQLException e) {
            if (isLockWaitTimeout(e.getSQLException())) {
                throw new CannotAcquireLockException("PT lock wait timed out", e);
            }
            throw e;
        }
    }

    /** 코드와 SQLState 가 모두 맞아야 한다. HY000 만으로는 무슨 오류인지 알 수 없고, 1205 의 뜻은 DB 마다 다르다. */
    private static boolean isLockWaitTimeout(SQLException e) {
        return e != null && e.getErrorCode() == LOCK_WAIT_TIMEOUT && GENERAL_ERROR.equals(e.getSQLState());
    }
}
