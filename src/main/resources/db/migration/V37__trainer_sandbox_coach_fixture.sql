-- V37__trainer_sandbox_coach_fixture.sql
-- 소유자 샌드박스에 코치 화면용 가상 자료를 넣었다는 표시. 합성 트레이너마다 하나이고, 행이 있으면 다시 넣지 않는다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 기존 샌드박스의 행은 만들지 않는다(행 없음 = 넣은 적 없음). 다른 표는 바꾸지 않는다.
-- base_date 는 자료의 기준이 된 KST 날짜, created_at 은 애플리케이션이 기록하는 UTC 다.
-- 정원 행(V20)은 샌드박스를 만들 때 생기고 초기화와 탈퇴 정리만 지운다. 그때 이 행도 함께 지워져 다시 넣을 수 있다.

CREATE TABLE IF NOT EXISTS trainer_sandbox_coach_fixture (
    trainer_id       CHAR(36)     NOT NULL,
    fixture_version  VARCHAR(32)  NOT NULL,
    base_date        DATE         NOT NULL,
    created_at       DATETIME     NOT NULL,
    PRIMARY KEY (trainer_id),
    CONSTRAINT fk_trainer_sandbox_coach_fixture_capacity
        FOREIGN KEY (trainer_id) REFERENCES trainer_member_capacities (trainer_id) ON DELETE CASCADE
);
