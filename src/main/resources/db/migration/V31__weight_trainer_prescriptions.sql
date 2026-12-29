-- V31__weight_trainer_prescriptions.sql
-- 회원이 지정한 트레이너 한 명에게 주는 중량 처방 허락과, 그 트레이너가 운동별로 정한 처방
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 애플리케이션이 UTC 로 기록한다. deload_until 은 KST 날짜이고 그날까지 포함한다.
-- 기존 회원의 행은 만들지 않는다(행 없음 = 허락하지 않음).

-- 회원마다 하나. 행이 있다는 것만으로는 유효하지 않다. 요청마다 연결(V15, V20), 공유 동의(V16),
-- 살아 있는 운동 공유(V16)를 다시 확인한다.
-- share_consent_id 는 허락할 때의 V16 공유 동의다. 끝난 동의는 되살아나지 않으므로 다시 동의해도 이 허락은 무효다.
-- V16 이 끝난 동의를 스스로 정리하므로 FK 는 걸지 않고 값만 비교한다.
CREATE TABLE IF NOT EXISTS weight_trainer_permissions (
    member_id         CHAR(36)     NOT NULL,
    permission_id     CHAR(36)     NOT NULL,
    trainer_id        CHAR(36)     NOT NULL,
    link_id           CHAR(36)     NOT NULL,
    share_consent_id  CHAR(36)     NOT NULL,
    granted_at        DATETIME(3)  NOT NULL,
    PRIMARY KEY (member_id),
    CONSTRAINT uq_weight_trainer_permissions_id UNIQUE (permission_id),
    CONSTRAINT fk_weight_trainer_permissions_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_weight_trainer_permissions_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_weight_trainer_permissions_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE,
    CONSTRAINT chk_weight_trainer_permissions_parties CHECK (member_id <> trainer_id)
);

-- 허락에 딸린 행이다. 회원이 허락을 끄거나 다른 트레이너로 바꾸면 처방과 메모도 함께 지워진다.
CREATE TABLE IF NOT EXISTS weight_trainer_prescriptions (
    permission_id    CHAR(36)      NOT NULL,
    exercise_id      VARCHAR(128)  NOT NULL,
    weight_kg        DECIMAL(6,2),
    is_fixed         TINYINT(1)    NOT NULL DEFAULT 0,
    max_weight_kg    DECIMAL(6,2),
    unit_kg          DECIMAL(6,2),
    min_reps         SMALLINT,
    max_reps         SMALLINT,
    target_rir       DECIMAL(3,1),
    deload_until     DATE,
    deload_percent   DECIMAL(4,2),
    note             VARCHAR(500),
    updated_at       DATETIME(3)   NOT NULL,
    PRIMARY KEY (permission_id, exercise_id),
    CONSTRAINT fk_weight_trainer_prescriptions_permission
        FOREIGN KEY (permission_id) REFERENCES weight_trainer_permissions (permission_id) ON DELETE CASCADE,
    -- NULL 은 정하지 않았다는 뜻이며 어느 조건에도 걸리지 않는다.
    CONSTRAINT chk_weight_trainer_prescriptions_weight CHECK (
        weight_kg > 0 AND weight_kg <= 500),
    CONSTRAINT chk_weight_trainer_prescriptions_max CHECK (
        max_weight_kg > 0 AND max_weight_kg <= 500),
    CONSTRAINT chk_weight_trainer_prescriptions_cap CHECK (weight_kg <= max_weight_kg),
    CONSTRAINT chk_weight_trainer_prescriptions_unit CHECK (unit_kg > 0 AND unit_kg <= 100),
    CONSTRAINT chk_weight_trainer_prescriptions_min_reps CHECK (min_reps BETWEEN 1 AND 50),
    CONSTRAINT chk_weight_trainer_prescriptions_max_reps CHECK (max_reps BETWEEN 1 AND 50),
    CONSTRAINT chk_weight_trainer_prescriptions_reps CHECK (min_reps <= max_reps),
    CONSTRAINT chk_weight_trainer_prescriptions_rir CHECK (target_rir BETWEEN 0 AND 10),
    CONSTRAINT chk_weight_trainer_prescriptions_deload CHECK (deload_percent > 0 AND deload_percent < 100),
    -- 고정할 무게가 없는 고정은 뜻이 없다.
    CONSTRAINT chk_weight_trainer_prescriptions_fixed CHECK (is_fixed = 0 OR weight_kg IS NOT NULL)
);
