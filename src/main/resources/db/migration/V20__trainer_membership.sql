-- V20__trainer_membership.sql
-- 트레이너별 정원, 일회용 참여 코드, 회원 신청과 승인 이력
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 모두 UTC. *_epoch 는 발급/신청 시점의 TrainerAccess.epoch 값이며 현재 값과 다르면 무효다.
-- 기존 trainer_links 는 옮기지 않는다. 승인 행이 없는 연결은 승인된 것으로 보지 않는다.
-- 사용자 FK 에 삭제 동작을 지정해 탈퇴 정리(WithdrawnUserDataPurger)가 그대로 동작한다.

-- 행이 없으면 정원 미설정이며 새 승인을 할 수 없다.
CREATE TABLE IF NOT EXISTS trainer_member_capacities (
    trainer_id   CHAR(36)  NOT NULL,
    max_members  INT       NOT NULL,
    updated_at   DATETIME  NOT NULL,
    PRIMARY KEY (trainer_id),
    CONSTRAINT chk_trainer_member_capacities_max CHECK (max_members BETWEEN 1 AND 10000),
    CONSTRAINT fk_trainer_member_capacities_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 추가만 한다. 계정이 삭제되면 식별자만 비운다.
CREATE TABLE IF NOT EXISTS trainer_capacity_audit (
    audit_id    BIGINT    NOT NULL AUTO_INCREMENT,
    trainer_id  CHAR(36),
    actor_id    CHAR(36),
    old_max     INT,
    new_max     INT       NOT NULL,
    created_at  DATETIME  NOT NULL,
    PRIMARY KEY (audit_id),
    CONSTRAINT fk_trainer_capacity_audit_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL,
    CONSTRAINT fk_trainer_capacity_audit_actor
        FOREIGN KEY (actor_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL
);

-- 트레이너마다 쓸 수 있는 코드 하나. 교체·철회·사용하면 행을 지운다. 원문 코드는 저장하지 않는다.
CREATE TABLE IF NOT EXISTS trainer_member_codes (
    trainer_id     CHAR(36)  NOT NULL,
    trainer_epoch  BIGINT    NOT NULL,
    code_hash      CHAR(64)  NOT NULL,
    expires_at     DATETIME  NOT NULL,
    PRIMARY KEY (trainer_id),
    CONSTRAINT uq_trainer_member_codes_hash UNIQUE (code_hash),
    CONSTRAINT fk_trainer_member_codes_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- status 는 마지막으로 저장한 상태다. 연결 해제나 계정 변경은 여기에 쓰지 않으므로
-- 실제 상태는 MembershipStore 처럼 계정·연결과 함께 판단한다.
CREATE TABLE IF NOT EXISTS trainer_memberships (
    application_id  CHAR(36)     NOT NULL,
    trainer_id      CHAR(36)     NOT NULL,
    member_id       CHAR(36)     NOT NULL,
    trainer_epoch   BIGINT       NOT NULL,
    member_epoch    BIGINT       NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    open_marker     TINYINT(1)   DEFAULT 1,
    code_hash       CHAR(64)     NOT NULL,
    link_id         CHAR(36),
    created_at      DATETIME     NOT NULL,
    approved_at     DATETIME,
    closed_at       DATETIME,
    PRIMARY KEY (application_id),
    -- 끝난 신청은 open_marker 가 NULL 이라 중복으로 보지 않는다. 열린 신청은 쌍마다 하나.
    CONSTRAINT uq_trainer_memberships_open UNIQUE (trainer_id, member_id, open_marker),
    -- 코드 하나로 만들 수 있는 신청은 하나
    CONSTRAINT uq_trainer_memberships_code UNIQUE (code_hash),
    CONSTRAINT uq_trainer_memberships_link UNIQUE (link_id),
    CONSTRAINT chk_trainer_memberships_status CHECK (
        (status IN ('PENDING', 'ACTIVE') AND open_marker IS NOT NULL AND open_marker = 1)
        OR (status IN ('REJECTED', 'CANCELED', 'RELEASED') AND open_marker IS NULL)
    ),
    CONSTRAINT fk_trainer_memberships_trainer
        FOREIGN KEY (trainer_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_memberships_member
        FOREIGN KEY (member_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_trainer_memberships_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_trainer_memberships_member ON trainer_memberships (member_id);
