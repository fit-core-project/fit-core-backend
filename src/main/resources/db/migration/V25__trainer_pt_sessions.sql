-- V25__trainer_pt_sessions.sql
-- PT 횟수 등록과 수업 결과 원장
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 행은 추가만 한다. 정정은 원래 행을 고치지 않고 부호가 반대인 REVERSAL 행으로 남긴다.
-- ledger_version 은 연결마다 1부터 빈틈없이 늘어난다. 가장 큰 값이 현재 요약의 version 이고, 행이 없으면 0 이다.
-- link_id 는 V15, appointment_id 는 V24 소유 식별자라 FK 를 걸지 않고 매 요청 권한 확인으로 막는다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리를 막지 않는다.
-- created_at 은 애플리케이션이 UTC 로 기록한다. 메모, 금액, 건강정보 컬럼은 두지 않는다.

CREATE TABLE IF NOT EXISTS trainer_pt_session_events (
    event_id             CHAR(36)     NOT NULL,
    link_id              VARCHAR(36)  NOT NULL,
    ledger_version       BIGINT       NOT NULL,
    request_id           CHAR(36)     NOT NULL,
    member_id            CHAR(36)     NOT NULL,
    trainer_id           CHAR(36)     NOT NULL,
    kind                 VARCHAR(16)  NOT NULL,
    quantity             INT          NOT NULL,
    deducted             SMALLINT     NOT NULL,
    appointment_id       VARCHAR(64),
    appointment_version  BIGINT,
    -- 기록할 때의 수업 종료 시각. 그 뒤에 등록한 횟수로는 차감하지 않는다.
    lesson_ended_at      DATETIME(3),
    reverses_id          CHAR(36),
    reason               VARCHAR(16),
    created_at           DATETIME(3)  NOT NULL,
    PRIMARY KEY (event_id),
    -- 연결 잠금이 어긋나도 같은 상태에서 계산한 두 기록이 함께 남지 못한다.
    CONSTRAINT uq_trainer_pt_session_events_version UNIQUE (link_id, ledger_version),
    CONSTRAINT uq_trainer_pt_session_events_request UNIQUE (link_id, request_id),
    -- 한 사건은 한 번만 정정한다 (NULL 은 중복으로 보지 않는다).
    CONSTRAINT uq_trainer_pt_session_events_reverses UNIQUE (reverses_id),
    CONSTRAINT fk_trainer_pt_session_events_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_pt_session_events_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_pt_session_events_kind CHECK (
        (kind = 'GRANT' AND quantity > 0 AND deducted = 0
            AND appointment_id IS NULL AND reverses_id IS NULL AND reason IS NULL)
        OR (kind = 'COMPLETED' AND quantity = 1 AND deducted BETWEEN 0 AND 1
            AND appointment_id IS NOT NULL AND lesson_ended_at IS NOT NULL AND reverses_id IS NULL AND reason IS NULL)
        OR (kind = 'NO_SHOW' AND quantity = 1 AND deducted = 0
            AND appointment_id IS NOT NULL AND lesson_ended_at IS NOT NULL AND reverses_id IS NULL AND reason IS NULL)
        OR (kind = 'REVERSAL' AND quantity < 0 AND deducted BETWEEN -1 AND 0
            AND reverses_id IS NOT NULL AND reason IS NOT NULL))
);
