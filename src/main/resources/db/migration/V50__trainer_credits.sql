-- V50__trainer_credits.sql
-- 트레이너별 AI 크레딧: 잔액, 소유자의 지급·회수 이력, 호출별 차감
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 모두 UTC. 결제, 자동 지급, 만료는 없다.
-- 어느 회원이 썼는지는 저장하지 않는다. 잔액은 트레이너와 연결된 회원이 함께 쓴다.
-- 잠금 순서는 V22 잠금 행(AI 호출만), 잔액, 차감 또는 이력이다.

-- 행이 없으면 잔액은 0 이다. 지급 합계 - 회수 합계 = available + held + spent
-- available: 지금 쓸 수 있음, held: 결과를 기다리거나 확인하지 못함, spent: 씀
CREATE TABLE IF NOT EXISTS trainer_credit_accounts (
    trainer_id  CHAR(36)     NOT NULL,
    available   BIGINT       NOT NULL,
    held        BIGINT       NOT NULL,
    spent       BIGINT       NOT NULL,
    updated_at  DATETIME(6)  NOT NULL,
    PRIMARY KEY (trainer_id),
    CONSTRAINT chk_trainer_credit_accounts_amounts CHECK (available >= 0 AND held >= 0 AND spent >= 0),
    CONSTRAINT fk_trainer_credit_accounts_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 추가만 한다. 계정이 삭제되면 식별자만 비운다. request_id 하나로는 한 번만 바뀐다.
CREATE TABLE IF NOT EXISTS trainer_credit_adjustments (
    adjustment_id    BIGINT        NOT NULL AUTO_INCREMENT,
    request_id       CHAR(36)      NOT NULL,
    trainer_id       CHAR(36),
    actor_id         CHAR(36),
    kind             VARCHAR(16)   NOT NULL,
    amount           BIGINT        NOT NULL,
    available_after  BIGINT        NOT NULL,
    reason           VARCHAR(200)  NOT NULL,
    created_at       DATETIME      NOT NULL,
    PRIMARY KEY (adjustment_id),
    CONSTRAINT uq_trainer_credit_adjustments_request UNIQUE (request_id),
    CONSTRAINT chk_trainer_credit_adjustments_kind CHECK (kind IN ('GRANT', 'REVOKE')),
    CONSTRAINT chk_trainer_credit_adjustments_amounts CHECK (amount > 0 AND available_after >= 0),
    CONSTRAINT fk_trainer_credit_adjustments_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL,
    CONSTRAINT fk_trainer_credit_adjustments_actor
        FOREIGN KEY (actor_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_trainer_credit_adjustments_trainer
    ON trainer_credit_adjustments (trainer_id, adjustment_id);

-- 크레딧을 쓰는 AI 호출마다 하나. reservation_id 는 V22 예약의 ID 다. 소유자와 샌드박스의 호출에는 행이 없다.
-- HELD: 결과 대기, SPENT: 씀 또는 확인 불가, RETURNED: 모델을 부르지 않아 돌려줌
CREATE TABLE IF NOT EXISTS trainer_credit_charges (
    reservation_id  CHAR(36)     NOT NULL,
    trainer_id      CHAR(36),
    amount          BIGINT       NOT NULL,
    tariff_version  INT          NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    created_at      DATETIME(6)  NOT NULL,
    closed_at       DATETIME(6),
    PRIMARY KEY (reservation_id),
    CONSTRAINT chk_trainer_credit_charges_amount CHECK (amount > 0),
    CONSTRAINT chk_trainer_credit_charges_status CHECK (status IN ('HELD', 'SPENT', 'RETURNED')),
    CONSTRAINT fk_trainer_credit_charges_account
        FOREIGN KEY (trainer_id) REFERENCES trainer_credit_accounts (trainer_id) ON DELETE SET NULL
);
