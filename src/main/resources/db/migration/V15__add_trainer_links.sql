-- V15__add_trainer_links.sql
-- 트레이너-회원 연결(trainer_links)과 일회용 초대(trainer_invites)
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 모두 UTC. *_epoch 는 발급/연결 시점의 TrainerAccess.epoch 값이며 현재 값과 다르면 무효다.
-- 탈퇴 정리(WithdrawnUserDataPurger)가 그대로 동작하도록 FK 에 삭제 동작을 지정한다.

CREATE TABLE IF NOT EXISTS trainer_links (
    link_id        CHAR(36)    NOT NULL,
    trainer_id     CHAR(36)    NOT NULL,
    member_id      CHAR(36)    NOT NULL,
    trainer_epoch  BIGINT      NOT NULL,
    member_epoch   BIGINT      NOT NULL,
    active_marker  TINYINT(1)  DEFAULT 1,
    created_at     DATETIME    NOT NULL,
    revoked_at     DATETIME,
    PRIMARY KEY (link_id),
    -- 해제된 연결은 active_marker 가 NULL 이라 중복으로 보지 않는다. 열린 연결은 쌍마다 하나.
    CONSTRAINT uq_trainer_links_active UNIQUE (trainer_id, member_id, active_marker),
    CONSTRAINT chk_trainer_links_active CHECK (active_marker = 1),
    CONSTRAINT fk_trainer_links_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_links_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_trainer_links_member ON trainer_links (member_id);

-- 원문 코드는 저장하지 않는다. code_hash 는 80비트 난수 코드의 SHA-256.
CREATE TABLE IF NOT EXISTS trainer_invites (
    invite_id         CHAR(36)  NOT NULL,
    trainer_id        CHAR(36)  NOT NULL,
    trainer_epoch     BIGINT    NOT NULL,
    routine_final_id  CHAR(36)  NOT NULL,
    code_hash         CHAR(64)  NOT NULL,
    created_at        DATETIME  NOT NULL,
    expires_at        DATETIME  NOT NULL,
    revoked_at        DATETIME,
    used_at           DATETIME,
    member_id         CHAR(36),
    link_id           CHAR(36),
    copied_final_id   CHAR(36),
    PRIMARY KEY (invite_id),
    CONSTRAINT uq_trainer_invites_code UNIQUE (code_hash),
    CONSTRAINT fk_trainer_invites_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_invites_final
        FOREIGN KEY (routine_final_id) REFERENCES routine_finals (routine_final_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_invites_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL,
    CONSTRAINT fk_trainer_invites_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE SET NULL,
    CONSTRAINT fk_trainer_invites_copy
        FOREIGN KEY (copied_final_id) REFERENCES routine_finals (routine_final_id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_trainer_invites_trainer ON trainer_invites (trainer_id, created_at);
