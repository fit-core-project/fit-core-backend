-- V29__login_sessions.sql
-- 소셜 로그인부터 최대 30일 동안 1시간짜리 액세스 토큰을 다시 받는 로그인 세션
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 갱신 쿠키의 원문은 저장하지 않고 SHA-256 해시만 둔다. 갱신할 때마다 current_hash 가 바뀐다.
-- login_id 는 로그인 토큰의 jti. 유일 제약이 로그인 하나로 세션을 두 번 만들지 못하게 하므로 로그아웃해도 행을 지우지 않는다.
-- social_account_id, access_epoch, login_at, expires_at 은 로그인 당시 값이며 갱신해도 바뀌지 않는다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리 때 함께 지운다.
-- 시각은 애플리케이션이 UTC 로 기록한다. IP, 기기 정보 컬럼은 두지 않는다.

CREATE TABLE IF NOT EXISTS login_sessions (
    session_id         CHAR(32)     NOT NULL,
    login_id           CHAR(36)     NOT NULL,
    user_id            CHAR(36)     NOT NULL,
    social_account_id  CHAR(36)     NOT NULL,
    access_epoch       BIGINT       NOT NULL,
    login_at           DATETIME(6)  NOT NULL,
    expires_at         DATETIME(6)  NOT NULL,
    current_hash       CHAR(64)     NOT NULL,
    previous_hash      CHAR(64),
    rotated_at         DATETIME(6)  NOT NULL,
    revoked_at         DATETIME(6),
    PRIMARY KEY (session_id),
    CONSTRAINT uq_login_sessions_login UNIQUE (login_id),
    CONSTRAINT fk_login_sessions_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);
