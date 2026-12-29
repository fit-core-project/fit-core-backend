-- V41__delegation_access.sql
-- 소유자가 이메일로 초대해 주는 개별 권한(운영자, 연구자), 그 권한의 MFA, 로그인별 화면 모드. 계약은 CONTRACT29.md
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 새 표만 만든다. 기존 표와 계정의 역할은 바꾸지 않으며, 행이 없으면 아무도 권한이 없다.
-- 시각은 애플리케이션이 UTC 로 기록한다. 이메일 원문, 초대 토큰 원문, IP 는 저장하지 않는다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리 때 함께 지운다. 이력은 FK 없이 두고 정리할 때 식별자만 지운다.

-- 아직 쓰지 않은 초대. 쓰거나 취소하면 행을 지우므로 같은 토큰은 다시 통하지 않는다.
-- token_hash 는 SHA-256, email_mac 은 서버 키로 만든 HMAC 이다.
-- 이 초대로 이메일 가입을 하면 signed_up_at 과 signup_user_id 가 생긴다. 권한은 아직 없고, 그 사용자만 같은 토큰으로 이어서 활성화한다.
-- 그 사용자가 탈퇴해 지워져도 signed_up_at 은 남으므로 같은 토큰으로 다시 가입할 수 없다.
CREATE TABLE IF NOT EXISTS delegation_invites (
    invite_id       CHAR(36)      NOT NULL,
    token_hash      CHAR(64)      NOT NULL,
    email_mac       CHAR(64)      NOT NULL,
    masked_email    VARCHAR(255)  NOT NULL,
    grant_type      VARCHAR(16)   NOT NULL,
    invited_by      CHAR(36)      NOT NULL,
    created_at      DATETIME(6)   NOT NULL,
    expires_at      DATETIME(6)   NOT NULL,
    signed_up_at    DATETIME(6),
    signup_user_id  CHAR(36),
    PRIMARY KEY (invite_id),
    CONSTRAINT uq_delegation_invites_token UNIQUE (token_hash),
    CONSTRAINT uq_delegation_invites_email UNIQUE (email_mac, grant_type),
    CONSTRAINT chk_delegation_invites_type CHECK (grant_type IN ('OPERATOR', 'RESEARCHER')),
    CONSTRAINT fk_delegation_invites_owner
        FOREIGN KEY (invited_by) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_delegation_invites_signup
        FOREIGN KEY (signup_user_id) REFERENCES user_profiles (user_id) ON DELETE SET NULL
);

-- 취소하면 행을 지운다. granted_by 가 지금의 소유자이고 access_epoch 가 그대로일 때만 유효하다.
CREATE TABLE IF NOT EXISTS delegation_grants (
    grant_id      CHAR(36)      NOT NULL,
    user_id       CHAR(36)      NOT NULL,
    grant_type    VARCHAR(16)   NOT NULL,
    granted_by    CHAR(36)      NOT NULL,
    access_epoch  BIGINT        NOT NULL,
    granted_at    DATETIME(6)   NOT NULL,
    PRIMARY KEY (grant_id),
    CONSTRAINT uq_delegation_grants_user UNIQUE (user_id, grant_type),
    CONSTRAINT chk_delegation_grants_type CHECK (grant_type IN ('OPERATOR', 'RESEARCHER')),
    CONSTRAINT fk_delegation_grants_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT fk_delegation_grants_owner
        FOREIGN KEY (granted_by) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 인증 앱의 비밀 값은 서버 키로 암호화한다. confirmed_at 이 없으면 등록 중이다.
-- last_step 은 마지막으로 쓴 TOTP 단계라서 같은 코드를 두 번 쓸 수 없다.
CREATE TABLE IF NOT EXISTS delegation_mfa (
    user_id          CHAR(36)      NOT NULL,
    sealed_secret    VARCHAR(255)  NOT NULL,
    confirmed_at     DATETIME(6),
    last_step        BIGINT        NOT NULL DEFAULT 0,
    failed_attempts  INT           NOT NULL DEFAULT 0,
    locked_until     DATETIME(6),
    PRIMARY KEY (user_id),
    CONSTRAINT fk_delegation_mfa_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 로그인 하나의 MFA 확인 시각과 고른 화면 모드. login_id 는 V29 의 login_id 와 같은 값이다.
CREATE TABLE IF NOT EXISTS auth_login_states (
    login_id         CHAR(36)      NOT NULL,
    user_id          CHAR(36)      NOT NULL,
    view_mode        VARCHAR(16),
    mfa_verified_at  DATETIME(6),
    created_at       DATETIME(6)   NOT NULL,
    PRIMARY KEY (login_id),
    CONSTRAINT fk_auth_login_states_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 추가만 한다. account_audit_logs 에 쓰면 안 된다: 그 표의 마지막 행이 기존 ADMIN 위임의 근거라서 위임이 끝나 버린다.
CREATE TABLE IF NOT EXISTS delegation_audit (
    audit_id        BIGINT        NOT NULL AUTO_INCREMENT,
    audit_action    VARCHAR(32)   NOT NULL,
    grant_type      VARCHAR(16),
    invite_id       CHAR(36),
    actor_user_id   CHAR(36),
    target_user_id  CHAR(36),
    created_at      DATETIME(6)   NOT NULL,
    PRIMARY KEY (audit_id)
);
