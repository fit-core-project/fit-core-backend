-- V14__add_trainer_account_access.sql
-- 회원/트레이너/관리자 역할, 접근 세대(epoch), 트레이너 신청, 계정 관리 이력
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 기존 role 컬럼(ROLE_USER/ROLE_MANAGER/ROLE_ADMIN)은 바꾸지 않는다. 기존 계정은 모두 MEMBER 로 시작한다.
-- user_profiles 로의 FK 는 두지 않는다: 운영 테이블의 collation 이 다르면 FK 생성이 실패해 기동이 막힌다.

ALTER TABLE user_profiles ADD COLUMN account_role    VARCHAR(16) NOT NULL DEFAULT 'MEMBER';
-- 역할·상태가 바뀔 때마다 1 증가
ALTER TABLE user_profiles ADD COLUMN access_epoch    BIGINT      NOT NULL DEFAULT 0;
-- 이 값보다 낮은 세대에 발급된 토큰은 거부
ALTER TABLE user_profiles ADD COLUMN min_token_epoch BIGINT      NOT NULL DEFAULT 0;

-- created_at, decided_at 은 UTC. 신청 취소는 행 삭제로 처리한다.
CREATE TABLE IF NOT EXISTS trainer_applications (
    application_id  BIGINT        NOT NULL AUTO_INCREMENT,
    user_id         VARCHAR(36)   NOT NULL,
    status          VARCHAR(16)   NOT NULL,
    display_name    VARCHAR(30)   NOT NULL,
    introduction    VARCHAR(300),
    notice_version  VARCHAR(20)   NOT NULL,
    reason_code     VARCHAR(32),
    created_at      DATETIME      NOT NULL,
    decided_at      DATETIME,
    PRIMARY KEY (application_id),
    CONSTRAINT chk_trainer_applications_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'REVOKED'))
);

CREATE INDEX idx_trainer_applications_user   ON trainer_applications (user_id, application_id);
CREATE INDEX idx_trainer_applications_status ON trainer_applications (status, application_id);

-- 사용자당 심사 대기 신청은 하나 (V12 와 같은 방식: NULL 은 중복으로 보지 않는다)
ALTER TABLE trainer_applications
    ADD COLUMN pending_user_sentinel VARCHAR(36)
        GENERATED ALWAYS AS (CASE WHEN status = 'PENDING' THEN user_id ELSE NULL END);

CREATE UNIQUE INDEX uk_trainer_applications_pending_user
    ON trainer_applications (pending_user_sentinel);

-- 추가만 한다. 자유문·이메일·IP 는 저장하지 않는다. created_at 은 UTC.
CREATE TABLE IF NOT EXISTS account_audit_logs (
    audit_id        BIGINT        NOT NULL AUTO_INCREMENT,
    actor_user_id   VARCHAR(36),
    target_user_id  VARCHAR(36),
    audit_action    VARCHAR(32)   NOT NULL,
    reason_code     VARCHAR(32),
    before_state    VARCHAR(32),
    after_state     VARCHAR(32),
    access_epoch    BIGINT,
    created_at      DATETIME      NOT NULL,
    PRIMARY KEY (audit_id)
);

CREATE INDEX idx_account_audit_target ON account_audit_logs (target_user_id, audit_id);
