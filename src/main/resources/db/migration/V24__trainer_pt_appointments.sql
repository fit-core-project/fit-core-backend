-- V24__trainer_pt_appointments.sql
-- 트레이너와 회원의 PT 일정. V19 루틴 일정 제안과는 독립이다. 새 테이블만 만든다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 날짜와 시각은 KST 벽시계 값 그대로다. created_at, updated_at 은 애플리케이션이 UTC 로 기록한다.

-- 같은 사람의 예약을 한 줄로 세우는 잠금 행. 예약할 때 처음 만든다.
-- 계정 행은 다른 코드와 교착되지 않게 공유 잠금만 하므로, 겹침 검사를 직렬화하는 것은 이 행이다.
CREATE TABLE IF NOT EXISTS trainer_pt_participants (
    user_id  CHAR(36)  NOT NULL,
    PRIMARY KEY (user_id),
    CONSTRAINT fk_trainer_pt_participants_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- PENDING 과 CONFIRMED 는 연결이 유효한 동안 [start_time, end_time) 을 두 사람 모두에게서 차지한다.
-- 시간 겹침은 제약으로 표현할 수 없어 위의 잠금 안에서 검사한다.
-- trainer_id, member_id 는 연결 행의 값과 같다. 탈퇴 정리는 연결의 FK 를 따라 이 행까지 지운다.
CREATE TABLE IF NOT EXISTS trainer_pt_appointments (
    appointment_id    CHAR(36)     NOT NULL,
    link_id           CHAR(36)     NOT NULL,
    trainer_id        CHAR(36)     NOT NULL,
    member_id         CHAR(36)     NOT NULL,
    appointment_date  DATE         NOT NULL,
    start_time        TIME         NOT NULL,
    end_time          TIME         NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    version           BIGINT       NOT NULL,
    created_at        DATETIME(3)  NOT NULL,
    updated_at        DATETIME(3)  NOT NULL,
    PRIMARY KEY (appointment_id),
    CONSTRAINT fk_trainer_pt_appointments_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_pt_appointments_time CHECK (start_time < end_time),
    CONSTRAINT chk_trainer_pt_appointments_status CHECK (
        status IN ('PENDING', 'CONFIRMED', 'DECLINED', 'CANCELLED'))
);

CREATE INDEX idx_trainer_pt_appointments_link ON trainer_pt_appointments (link_id, appointment_date);
CREATE INDEX idx_trainer_pt_appointments_trainer ON trainer_pt_appointments (trainer_id, appointment_date);
CREATE INDEX idx_trainer_pt_appointments_member ON trainer_pt_appointments (member_id, appointment_date);
