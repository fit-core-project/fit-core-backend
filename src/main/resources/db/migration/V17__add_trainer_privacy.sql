-- V17__add_trainer_privacy.sql
-- 트레이너 기능의 목적별 동의·감사 기록과 AI 품질 집계
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 모두 UTC, 날짜는 KST 기준. 기존 회원의 행은 만들지 않는다(행 없음 = 미동의).

CREATE TABLE IF NOT EXISTS trainer_privacy_consents (
    user_id         VARCHAR(36)  NOT NULL,
    purpose         VARCHAR(16)  NOT NULL,
    granted         TINYINT(1)   NOT NULL DEFAULT 0,
    notice_version  VARCHAR(32)  NOT NULL,
    generation      BIGINT       NOT NULL DEFAULT 0,
    access_epoch    BIGINT       NOT NULL DEFAULT 0,
    subject_key     CHAR(36),
    granted_at      DATETIME(6),
    withdrawn_at    DATETIME(6),
    PRIMARY KEY (user_id, purpose),
    CONSTRAINT uq_trainer_privacy_consents_subject UNIQUE (subject_key),
    CONSTRAINT chk_trainer_privacy_consents_purpose CHECK (purpose IN ('SERVICE', 'SENSITIVE', 'QUALITY'))
);

CREATE TABLE IF NOT EXISTS trainer_privacy_consent_audit (
    audit_id        BIGINT       NOT NULL AUTO_INCREMENT,
    user_id         VARCHAR(36)  NOT NULL,
    purpose         VARCHAR(16)  NOT NULL,
    action          VARCHAR(16)  NOT NULL,
    reason          VARCHAR(32)  NOT NULL,
    notice_version  VARCHAR(32)  NOT NULL,
    generation      BIGINT       NOT NULL,
    occurred_at     DATETIME(6)  NOT NULL,
    PRIMARY KEY (audit_id)
);

CREATE INDEX idx_trainer_privacy_audit_user ON trainer_privacy_consent_audit (user_id, audit_id);

-- 사용자 식별자 없는 일별 운영 집계
CREATE TABLE IF NOT EXISTS trainer_privacy_ai_daily (
    metric_date     DATE         NOT NULL,
    feature         VARCHAR(16)  NOT NULL,
    outcome         VARCHAR(16)  NOT NULL,
    reason_code     VARCHAR(32)  NOT NULL,
    latency_bucket  VARCHAR(16)  NOT NULL,
    call_count      BIGINT       NOT NULL,
    PRIMARY KEY (metric_date, feature, outcome, reason_code, latency_bucket)
);

-- 그날 이용자 수의 하한(최소 집단 기준까지만 셈). 누구인지는 저장하지 않는다.
-- reason_code 는 'ALL'(기능 전체) 또는 그 오류를 겪은 이용자를 센 오류 코드
CREATE TABLE IF NOT EXISTS trainer_privacy_ai_contributors (
    metric_date     DATE         NOT NULL,
    feature         VARCHAR(16)  NOT NULL,
    reason_code     VARCHAR(32)  NOT NULL,
    contributors    INT          NOT NULL,
    PRIMARY KEY (metric_date, feature, reason_code)
);

-- 품질 개선에 동의한 회원의 수정 유형. subject_key 는 동의할 때마다 새로 만드는 임의 값이다.
CREATE TABLE IF NOT EXISTS trainer_privacy_corrections (
    subject_key      CHAR(36)     NOT NULL,
    occurred_on      DATE         NOT NULL,
    feature          VARCHAR(16)  NOT NULL,
    correction_type  VARCHAR(32)  NOT NULL,
    PRIMARY KEY (subject_key, occurred_on, feature, correction_type),
    CONSTRAINT fk_trainer_privacy_corrections_subject
        FOREIGN KEY (subject_key) REFERENCES trainer_privacy_consents (subject_key) ON DELETE CASCADE
);

CREATE INDEX idx_trainer_privacy_corrections_date ON trainer_privacy_corrections (occurred_on);

-- window_start 포함, window_end 제외
CREATE TABLE IF NOT EXISTS trainer_privacy_reports (
    window_end      DATE         NOT NULL,
    window_start    DATE         NOT NULL,
    payload         TEXT         NOT NULL,
    created_at      DATETIME(6)  NOT NULL,
    PRIMARY KEY (window_end)
);
