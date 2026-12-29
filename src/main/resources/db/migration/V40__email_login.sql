-- V40__email_login.sql
-- 이메일·비밀번호 로그인과 이메일 확인 코드
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 이메일 로그인은 social_accounts 의 한 행이다. provider = 'email', provider_id = 소문자로 바꾼 주소.
-- 그래서 로그인 세션, 연결·해제, 탈퇴, 권한 확인이 소셜 로그인과 똑같이 동작한다. 기존 행은 바꾸지 않는다.
-- 시각은 애플리케이션이 UTC 로 기록한다.

-- 비밀번호는 해시만 둔다. 로그인 행이 지워지면(해제, 탈퇴) 함께 지운다.
CREATE TABLE IF NOT EXISTS email_credentials (
    social_account_id  CHAR(36)      NOT NULL,
    password_hash      VARCHAR(255)  NOT NULL,
    changed_at         DATETIME(6)   NOT NULL,
    PRIMARY KEY (social_account_id),
    CONSTRAINT fk_email_credentials_social
        FOREIGN KEY (social_account_id) REFERENCES social_accounts (id) ON DELETE CASCADE
);

-- 메일로 보낸 확인 코드. 코드 원문은 두지 않고 서버 키로 만든 HMAC 만 둔다. 쓰거나 만료되면 행을 지운다.
-- social_account_id 와 access_epoch 는 로그인한 사람이 이메일을 연결할 때만 있다. 확인할 때 지금 로그인과 비교하므로 FK 는 두지 않는다.
CREATE TABLE IF NOT EXISTS email_challenges (
    challenge_id       CHAR(32)      NOT NULL,
    purpose            VARCHAR(8)    NOT NULL,
    email              VARCHAR(254)  NOT NULL,
    code_hash          CHAR(64)      NOT NULL,
    social_account_id  CHAR(36),
    access_epoch       BIGINT,
    attempts           INT           NOT NULL DEFAULT 0,
    expires_at         DATETIME(6)   NOT NULL,
    PRIMARY KEY (challenge_id)
);

CREATE INDEX idx_email_challenges_email   ON email_challenges (email, purpose);
CREATE INDEX idx_email_challenges_expires ON email_challenges (expires_at);
