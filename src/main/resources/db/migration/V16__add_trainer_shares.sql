-- V16__add_trainer_shares.sql
-- 회원이 연결된 트레이너 한 명에게 기록을 하나씩 공유한 승인 이력.
-- 기록 내용은 복사하지 않는다. 승인 당시 미리보기의 SHA-256 만 두고, 조회할 때마다 원본과 비교한다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 사용자·연결·기록 테이블로 가는 FK 는 두지 않는다 (기존 탈퇴 삭제 순서를 막지 않기 위함). ShareSweeper 가 정리한다.

CREATE TABLE trainer_share_consents (
    consent_id      CHAR(36)     NOT NULL,
    link_id         CHAR(36)     NOT NULL,
    active_link_id  CHAR(36),
    member_id       CHAR(36)     NOT NULL,
    trainer_id      CHAR(36)     NOT NULL,
    member_epoch    BIGINT       NOT NULL,
    trainer_epoch   BIGINT       NOT NULL,
    -- 이 동의를 받을 때의 민감정보 동의 세대(V17 TrainerConsent.sensitiveEpoch).
    -- 지금 세대와 다르면 이 동의와 여기에 딸린 공유는 모두 무효다. 공유 행에는 따로 두지 않는다.
    sensitive_epoch BIGINT       NOT NULL,
    notice_version  VARCHAR(40)  NOT NULL,
    granted_at      DATETIME     NOT NULL,
    ended_at        DATETIME,
    end_reason      VARCHAR(24),
    PRIMARY KEY (consent_id),
    -- 연결마다 유효한 동의는 하나. 끝난 동의는 NULL 이라 중복으로 보지 않는다.
    CONSTRAINT uq_trainer_share_consents_active UNIQUE (active_link_id),
    CONSTRAINT chk_trainer_share_consents_state CHECK (
        (ended_at IS NULL AND active_link_id IS NOT NULL)
        OR (ended_at IS NOT NULL AND active_link_id IS NULL)
    )
);

CREATE INDEX idx_trainer_share_consents_member ON trainer_share_consents (member_id);
CREATE INDEX idx_trainer_share_consents_trainer ON trainer_share_consents (trainer_id);

CREATE TABLE trainer_shares (
    share_id      CHAR(36)     NOT NULL,
    consent_id    CHAR(36)     NOT NULL,
    link_id       CHAR(36)     NOT NULL,
    item_type     VARCHAR(16)  NOT NULL,
    item_id       CHAR(36),
    content_hash  CHAR(64),
    approved_at   DATETIME     NOT NULL,
    expires_at    DATETIME     NOT NULL,
    ended_at      DATETIME,
    end_reason    VARCHAR(24),
    PRIMARY KEY (share_id),
    CONSTRAINT fk_trainer_shares_consent
        FOREIGN KEY (consent_id) REFERENCES trainer_share_consents (consent_id) ON DELETE CASCADE,
    CONSTRAINT uq_trainer_shares_item UNIQUE (link_id, item_type, item_id),
    CONSTRAINT chk_trainer_shares_type CHECK (item_type IN ('ROUTINE', 'WORKOUT', 'DIET')),
    -- 끝난 공유에는 원본을 가리키는 값이 남지 않는다.
    CONSTRAINT chk_trainer_shares_state CHECK (
        (ended_at IS NULL AND item_id IS NOT NULL AND content_hash IS NOT NULL)
        OR (ended_at IS NOT NULL AND item_id IS NULL AND content_hash IS NULL)
    )
);

CREATE INDEX idx_trainer_shares_consent ON trainer_shares (consent_id);
