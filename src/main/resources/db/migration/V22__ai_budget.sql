-- V22__ai_budget.sql
-- 유료 모델 호출의 금액 원장: 지급 주기, 호출별 최대 비용 예약과 정산
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 금액은 마이크로달러(100만분의 1달러) 정수, 시각은 UTC.
-- 사용자·트레이너 식별자, 인증 토큰, 요청·응답 원문은 저장하지 않는다. 토큰 "개수"만 남긴다.

-- 예약·정산·주기 등록은 모두 이 한 행을 먼저 잠근다. 행이 없으면 예약할 수 없다.
CREATE TABLE IF NOT EXISTS ai_budget_lock (
    lock_id  TINYINT  NOT NULL,
    PRIMARY KEY (lock_id),
    CONSTRAINT chk_ai_budget_lock_single CHECK (lock_id = 1)
);

INSERT INTO ai_budget_lock (lock_id)
    SELECT 1 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM ai_budget_lock);

-- 확인된 지급 주기. 처음 예약할 때 등록하며 external_micro 를 올리는 것 말고는 바꾸지 않는다.
CREATE TABLE IF NOT EXISTS ai_budget_cycles (
    cycle_id             VARCHAR(64)  NOT NULL,
    starts_at            DATETIME     NOT NULL,
    expires_at           DATETIME     NOT NULL,
    grant_micro          BIGINT       NOT NULL,
    external_micro       BIGINT       NOT NULL,
    qa_held_micro        BIGINT       NOT NULL,
    reserve_micro        BIGINT       NOT NULL,
    member_limit_micro   BIGINT       NOT NULL,
    trainer_limit_micro  BIGINT       NOT NULL,
    created_at           DATETIME(6)  NOT NULL,
    PRIMARY KEY (cycle_id),
    CONSTRAINT chk_ai_budget_cycles_period CHECK (expires_at > starts_at),
    CONSTRAINT chk_ai_budget_cycles_amounts CHECK (
        grant_micro > 0 AND external_micro >= 0 AND qa_held_micro >= 0 AND reserve_micro >= 0
        AND member_limit_micro >= 0 AND trainer_limit_micro >= 0
        AND qa_held_micro + reserve_micro + member_limit_micro + trainer_limit_micro <= grant_micro)
);

-- request_id 는 주기가 바뀌어도 다시 쓸 수 없다.
-- HELD: 결과 대기, SETTLED: charged_micro 로 정산, UNUSED: 호출 안 함, UNKNOWN: 확인 불가라 예약액 전체를 계속 차감
CREATE TABLE IF NOT EXISTS ai_budget_reservations (
    reservation_id      CHAR(36)     NOT NULL,
    request_id          CHAR(36)     NOT NULL,
    cycle_id            VARCHAR(64)  NOT NULL,
    pool                VARCHAR(16)  NOT NULL,
    feature             VARCHAR(16)  NOT NULL,
    model               VARCHAR(80)  NOT NULL,
    max_input           INT          NOT NULL,
    max_output          INT          NOT NULL,
    input_price_micro   BIGINT       NOT NULL,
    output_price_micro  BIGINT       NOT NULL,
    reserved_micro      BIGINT       NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    charged_micro       BIGINT       NOT NULL DEFAULT 0,
    input_tokens        INT,
    output_tokens       INT,
    created_at          DATETIME(6)  NOT NULL,
    closed_at           DATETIME(6),
    PRIMARY KEY (reservation_id),
    CONSTRAINT uq_ai_budget_reservations_request UNIQUE (request_id),
    CONSTRAINT fk_ai_budget_reservations_cycle
        FOREIGN KEY (cycle_id) REFERENCES ai_budget_cycles (cycle_id),
    CONSTRAINT chk_ai_budget_reservations_pool CHECK (pool IN ('MEMBER', 'TRAINER')),
    CONSTRAINT chk_ai_budget_reservations_status CHECK (status IN ('HELD', 'SETTLED', 'UNUSED', 'UNKNOWN')),
    CONSTRAINT chk_ai_budget_reservations_amounts CHECK (
        reserved_micro > 0 AND charged_micro >= 0 AND charged_micro <= reserved_micro)
);

CREATE INDEX IF NOT EXISTS idx_ai_budget_reservations_cycle ON ai_budget_reservations (cycle_id, pool);
