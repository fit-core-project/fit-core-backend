-- 같은 승인 트레이너의 회원끼리 쓰는 챌린지. 회원이 직접 참가하기 전에는 어떤 행도 만들지 않는다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 계정 하드 삭제(WithdrawnUserDataPurger)는 user_profiles FK 의 CASCADE 로 아래 세 테이블까지 지운다.
-- *_at 컬럼은 UTC.

CREATE TABLE IF NOT EXISTS trainer_challenge_participations (
    participation_id      CHAR(36)     NOT NULL,
    trainer_id            CHAR(36)     NOT NULL,
    user_id               CHAR(36)     NOT NULL,
    link_id               VARCHAR(36)  NOT NULL,
    member_epoch          BIGINT       NOT NULL,
    trainer_epoch         BIGINT       NOT NULL,
    alias                 VARCHAR(24)  NOT NULL,
    alias_key             VARCHAR(24)  NOT NULL,
    color                 VARCHAR(16)  NOT NULL,
    avatar                VARCHAR(16)  NOT NULL,
    intro                 VARCHAR(80),
    visibility            VARCHAR(16)  NOT NULL,
    goal_days             INT          NOT NULL,
    goal_from             DATE         NOT NULL,
    next_goal_days        INT,
    next_goal_from        DATE,
    profile_version       INT          NOT NULL,
    join_notice_version   VARCHAR(40)  NOT NULL,
    joined_at             DATETIME     NOT NULL,
    delta_notice_version  VARCHAR(40),
    delta_consented_at    DATETIME,
    PRIMARY KEY (participation_id),
    CONSTRAINT uq_trainer_challenge_member UNIQUE (trainer_id, user_id),
    CONSTRAINT uq_trainer_challenge_alias UNIQUE (trainer_id, alias_key),
    CONSTRAINT fk_trainer_challenge_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_challenge_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_challenge_goal CHECK (goal_days BETWEEN 1 AND 7),
    CONSTRAINT chk_trainer_challenge_next_goal CHECK (next_goal_days IS NULL OR next_goal_days BETWEEN 1 AND 7)
);

CREATE INDEX idx_trainer_challenge_link ON trainer_challenge_participations (link_id, user_id);

CREATE TABLE IF NOT EXISTS trainer_challenge_reports (
    report_id         CHAR(36)  NOT NULL,
    participation_id  CHAR(36)  NOT NULL,
    reporter_user_id  CHAR(36)  NOT NULL,
    profile_version   INT       NOT NULL,
    PRIMARY KEY (report_id),
    CONSTRAINT uq_trainer_challenge_report UNIQUE (participation_id, reporter_user_id),
    CONSTRAINT fk_trainer_challenge_report_target
        FOREIGN KEY (participation_id) REFERENCES trainer_challenge_participations (participation_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_challenge_report_user
        FOREIGN KEY (reporter_user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 동의와 철회 이력. 참가를 취소해도 남고 계정 하드 삭제 때 지워진다. 별칭·점수·변화량은 담지 않는다.
CREATE TABLE IF NOT EXISTS trainer_challenge_consent_events (
    event_id        CHAR(36)     NOT NULL,
    user_id         CHAR(36)     NOT NULL,
    link_id         VARCHAR(36)  NOT NULL,
    consent_item    VARCHAR(16)  NOT NULL,
    consent_action  VARCHAR(16)  NOT NULL,
    notice_version  VARCHAR(40)  NOT NULL,
    occurred_at     DATETIME     NOT NULL,
    PRIMARY KEY (event_id),
    CONSTRAINT fk_trainer_challenge_consent_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);
