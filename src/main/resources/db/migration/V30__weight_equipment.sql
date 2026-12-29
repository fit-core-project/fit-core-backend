-- V30__weight_equipment.sql
-- 회원이 등록한 헬스장 장비. 운동마다 다니는 헬스장의 머신 별명, 증량 단위, 고를 수 있는 중량 목록을 둔다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- weights_kg 는 오름차순, 중복 없는 kg 값을 쉼표로 이은 것. 목록이 없으면 빈 문자열.
-- selected_marker 는 지금 쓰는 장비면 1, 아니면 NULL. NULL 은 중복으로 보지 않으므로 운동마다 하나만 고를 수 있다.
-- shared_with_trainer 는 본인이 켠 공유 여부일 뿐이다. 트레이너의 권한은 요청마다 연결과 운동 공유로 따로 확인한다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리 때 함께 지운다. 시각은 애플리케이션이 UTC 로 기록한다.

CREATE TABLE IF NOT EXISTS weight_equipment (
    equipment_id         CHAR(36)      NOT NULL,
    user_id              CHAR(36)      NOT NULL,
    gym_name             VARCHAR(100)  NOT NULL,
    machine_alias        VARCHAR(100)  NOT NULL,
    exercise_id          VARCHAR(128)  NOT NULL,
    unit_kg              DECIMAL(6,2)  NOT NULL,
    weights_kg           TEXT          NOT NULL,
    selected_marker      TINYINT(1),
    shared_with_trainer  TINYINT(1)    NOT NULL DEFAULT 0,
    created_at           DATETIME(6)   NOT NULL,
    updated_at           DATETIME(6)   NOT NULL,
    PRIMARY KEY (equipment_id),
    CONSTRAINT uq_weight_equipment_selected UNIQUE (user_id, exercise_id, selected_marker),
    CONSTRAINT chk_weight_equipment_selected CHECK (selected_marker = 1),
    CONSTRAINT fk_weight_equipment_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);
