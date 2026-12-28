-- V21__ai_request_limits.sql
-- 유료 AI 요청 수의 일별 예약 (회원별, 회원의 기능별, 트레이너별, 전체)
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- reserved_calls 는 외부 요청 직전에 예약한 횟수다. 실제 과금 횟수나 금액이 아니며 실패해도 되돌리지 않는다.
-- bucket_key: GLOBAL | ACCOUNT:<user_id> | TRAINER:<user_id> | FEATURE:<기능>:<user_id>
-- 기능은 ROUTINE, DIET, WORKOUT, SUPPLEMENT, IMAGE. 복합 요청은 해당 기능 행을 모두 늘리고 나머지는 한 번만 늘린다.

CREATE TABLE IF NOT EXISTS ai_request_limits (
    bucket_key      VARCHAR(64)  NOT NULL,
    usage_date      DATE         NOT NULL,   -- KST 기준
    user_id         CHAR(36),                -- GLOBAL 은 NULL. 계정 하드 삭제 때 함께 지우기 위한 값
    reserved_calls  INT          NOT NULL DEFAULT 0,
    PRIMARY KEY (bucket_key, usage_date),
    CONSTRAINT fk_ai_request_limits_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_ai_request_limits_reserved CHECK (reserved_calls >= 0)
);

CREATE INDEX idx_ai_request_limits_date ON ai_request_limits (usage_date);
