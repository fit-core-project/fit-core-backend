-- V39__invitations.sql
-- 소유자 → 트레이너, 트레이너 → 회원 일회용 초대와, 승인이 필요한 회원 신청 QR
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 모두 UTC. *_epoch 는 발급/사용 시점의 TrainerAccess.epoch 값이며 현재 값과 다르면 무효다.
-- 관리자 초대는 여기에 두지 않는다. 루틴 초대(V15), 참여 코드(V20)와도 별개이며 서로 바꿔 쓸 수 없다.
-- 한 번 쓰거나 철회한 코드가 다시 쓰이지 않도록 행을 지우지 않는다. 쓴 회원이 탈퇴해도 claimed_at 이 남는다.

CREATE TABLE IF NOT EXISTS invitations (
    invitation_id  CHAR(36)     NOT NULL,
    kind           VARCHAR(16)  NOT NULL,
    -- 초대한 소유자 또는 트레이너
    actor_id       CHAR(36)     NOT NULL,
    actor_epoch    BIGINT       NOT NULL,
    -- 256비트 난수 코드의 SHA-256
    code_hash      CHAR(64)     NOT NULL,
    -- QR 만 원문을 둔다. 벽에 붙여 누구나 보는 값이고 승인 대기 신청만 만들 수 있으며, 같은 QR 을 다시 보여 줘야 한다.
    qr_code        CHAR(43),
    -- 쓰고 있는 QR 이면 1. 트레이너마다 하나 (V20 의 open_marker 와 같은 방식)
    open_qr        TINYINT(1),
    created_at     DATETIME     NOT NULL,
    expires_at     DATETIME,
    revoked_at     DATETIME,
    -- 가입하면서 쓴 회원 초대는 claimed_at 만 있고, 동의한 뒤 연결되면 completed_at 이 생긴다.
    claimed_at     DATETIME,
    completed_at   DATETIME,
    -- 초대를 쓴 사용자
    user_id        CHAR(36),
    user_epoch     BIGINT,
    PRIMARY KEY (invitation_id),
    CONSTRAINT uq_invitations_code UNIQUE (code_hash),
    CONSTRAINT uq_invitations_open_qr UNIQUE (actor_id, open_qr),
    CONSTRAINT chk_invitations_kind CHECK (
        (kind IN ('TRAINER', 'MEMBER') AND expires_at IS NOT NULL AND qr_code IS NULL AND open_qr IS NULL)
        OR (kind = 'APPLICATION' AND expires_at IS NULL AND qr_code IS NOT NULL AND claimed_at IS NULL)
    ),
    CONSTRAINT chk_invitations_open_qr CHECK (open_qr IS NULL OR (open_qr = 1 AND revoked_at IS NULL)),
    CONSTRAINT chk_invitations_completed CHECK (completed_at IS NULL OR (claimed_at IS NOT NULL AND revoked_at IS NULL)),
    CONSTRAINT fk_invitations_actor
        FOREIGN KEY (actor_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_invitations_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_invitations_actor ON invitations (actor_id, created_at);

-- QR 로 가입한 계정이 동의를 마치고 신청할 때까지 원래 QR 을 가리킨다. 계정마다 하나이고, 신청도 자리도 권한도 아니다.
-- 코드나 해시는 두지 않는다. 쓸 수 있는지는 늘 원래 QR 행으로 판단하므로 QR 을 바꾸거나 철회하면 함께 끝난다.
CREATE TABLE IF NOT EXISTS invitation_qr_signups (
    user_id        CHAR(36)  NOT NULL,
    user_epoch     BIGINT    NOT NULL,
    invitation_id  CHAR(36)  NOT NULL,
    created_at     DATETIME  NOT NULL,
    -- 동의하고 신청한 시각. 그 신청이 끝나도 다시 쓸 수 없다.
    completed_at   DATETIME,
    PRIMARY KEY (user_id),
    CONSTRAINT fk_invitation_qr_signups_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_invitation_qr_signups_invitation
        FOREIGN KEY (invitation_id) REFERENCES invitations (invitation_id) ON DELETE CASCADE
);
