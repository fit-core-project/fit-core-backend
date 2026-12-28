-- V19__trainer_coaching.sql
-- 코칭 확장: 공유 항목 코멘트, 일정 제안과 수락, 인앱 알림, 본인 전용 컨디션 체크인
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- link_id/share_id 는 V15/V16 소유 식별자라 FK 를 걸지 않고 매 요청 권한 확인으로 막는다.
-- 사용자·루틴 FK 는 모두 ON DELETE CASCADE: 탈퇴 데이터 정리와 루틴 삭제를 막지 않는다.
-- created_at 등 시각 컬럼은 애플리케이션이 UTC 로 기록한다.

CREATE TABLE IF NOT EXISTS trainer_coaching_comments (
    comment_id   CHAR(36)     NOT NULL,
    link_id      VARCHAR(36)  NOT NULL,
    share_id     VARCHAR(36)  NOT NULL,
    member_id    CHAR(36)     NOT NULL,
    trainer_id   CHAR(36)     NOT NULL,
    author_role  VARCHAR(8)   NOT NULL,
    parent_id    CHAR(36),
    request_id   CHAR(36)     NOT NULL,
    body         VARCHAR(500),
    created_at   DATETIME(3)  NOT NULL,
    deleted_at   DATETIME(3),
    PRIMARY KEY (comment_id),
    CONSTRAINT uq_trainer_coaching_comments_request UNIQUE (link_id, share_id, author_role, request_id),
    CONSTRAINT fk_trainer_coaching_comments_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_coaching_comments_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_coaching_comments_role CHECK (author_role IN ('MEMBER', 'TRAINER'))
);

CREATE INDEX idx_trainer_coaching_comments_thread
    ON trainer_coaching_comments (link_id, share_id, created_at);
CREATE INDEX idx_trainer_coaching_comments_rate
    ON trainer_coaching_comments (link_id, author_role, created_at);

-- active_slot: 대기 제안은 link:copy:P, 수락본은 link:copy:A, 종료되면 NULL.
-- UNIQUE 라서 복제본마다 대기 제안과 수락본이 하나씩만 존재한다 (NULL 은 중복으로 보지 않는다).
CREATE TABLE IF NOT EXISTS trainer_coaching_schedules (
    schedule_id       CHAR(36)     NOT NULL,
    link_id           VARCHAR(36)  NOT NULL,
    member_id         CHAR(36)     NOT NULL,
    trainer_id        CHAR(36)     NOT NULL,
    routine_final_id  CHAR(36)     NOT NULL,
    request_id        CHAR(36)     NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    active_slot       VARCHAR(80),
    created_at        DATETIME(3)  NOT NULL,
    accepted_at       DATETIME(3),
    closed_at         DATETIME(3),
    PRIMARY KEY (schedule_id),
    CONSTRAINT uq_trainer_coaching_schedules_request UNIQUE (link_id, request_id),
    CONSTRAINT uq_trainer_coaching_schedules_slot UNIQUE (active_slot),
    CONSTRAINT fk_trainer_coaching_schedules_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_coaching_schedules_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_coaching_schedules_final
        FOREIGN KEY (routine_final_id) REFERENCES routine_finals (routine_final_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_coaching_schedules_status CHECK (
        status IN ('PROPOSED', 'ACCEPTED', 'DECLINED', 'WITHDRAWN', 'SUPERSEDED', 'CANCELLED'))
);

CREATE INDEX idx_trainer_coaching_schedules_link
    ON trainer_coaching_schedules (link_id, created_at);

CREATE TABLE IF NOT EXISTS trainer_coaching_schedule_days (
    schedule_id   CHAR(36)  NOT NULL,
    planned_date  DATE      NOT NULL,
    PRIMARY KEY (schedule_id, planned_date),
    CONSTRAINT fk_trainer_coaching_schedule_days_schedule
        FOREIGN KEY (schedule_id) REFERENCES trainer_coaching_schedules (schedule_id) ON DELETE CASCADE
);

-- 알림에는 본문·이름·기록 값을 저장하지 않는다.
CREATE TABLE IF NOT EXISTS trainer_coaching_notices (
    notice_id     CHAR(36)     NOT NULL,
    recipient_id  CHAR(36)     NOT NULL,
    link_id       VARCHAR(36)  NOT NULL,
    kind          VARCHAR(24)  NOT NULL,
    target_id     VARCHAR(36)  NOT NULL,
    created_at    DATETIME(3)  NOT NULL,
    read_at       DATETIME(3),
    PRIMARY KEY (notice_id),
    CONSTRAINT fk_trainer_coaching_notices_recipient
        FOREIGN KEY (recipient_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

CREATE INDEX idx_trainer_coaching_notices_recipient
    ON trainer_coaching_notices (recipient_id, created_at);

-- 본인 전용. link_id 가 없으며 트레이너가 읽는 경로도 없다.
CREATE TABLE IF NOT EXISTS trainer_coaching_checkins (
    user_id        CHAR(36)     NOT NULL,
    check_date     DATE         NOT NULL,
    energy         SMALLINT     NOT NULL,
    sleep_quality  SMALLINT     NOT NULL,
    soreness       SMALLINT     NOT NULL,
    updated_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (user_id, check_date),
    CONSTRAINT fk_trainer_coaching_checkins_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_coaching_checkins_range CHECK (
        energy BETWEEN 1 AND 5 AND sleep_quality BETWEEN 1 AND 5 AND soreness BETWEEN 1 AND 5)
);
