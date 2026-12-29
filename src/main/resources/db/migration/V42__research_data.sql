-- V42__research_data.sql
-- 연구 목적별 선택 동의와 주간 익명 평균
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 애플리케이션이 UTC 로 기록하고, 날짜는 KST 기준이다.

-- 행 없음 = 미동의. 기존 회원의 행은 만들지 않는다. 다른 동의(V17, V27, V32)와는 별개이며 서로 대신하지 않는다.
-- 동의할 때마다 새 행을 만들고 끝나면 ended_at 만 채우므로 이 표가 곧 이력이다.
-- ended_at 이 NULL 이어도 notice_version 이나 access_epoch 가 지금 값과 다르면 효력이 없다.
-- counted_from 은 동의한 다음 월요일이다. 그 전의 기록은 다시 동의해도 쓰지 않는다.
-- 소유자 샌드박스의 합성 계정(V28)은 동의할 수 없어 행이 생기지 않는다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리 때 함께 지운다.
CREATE TABLE IF NOT EXISTS research_consents (
    consent_id      BIGINT       NOT NULL AUTO_INCREMENT,
    user_id         CHAR(36)     NOT NULL,
    purpose         VARCHAR(16)  NOT NULL,
    notice_version  VARCHAR(32)  NOT NULL,
    access_epoch    BIGINT       NOT NULL,
    granted_at      DATETIME(6)  NOT NULL,
    counted_from    DATE         NOT NULL,
    ended_at        DATETIME(6),
    end_reason      VARCHAR(16),
    PRIMARY KEY (consent_id),
    CONSTRAINT fk_research_consents_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_research_consents_purpose CHECK (purpose IN ('TRAINING', 'NUTRITION', 'RECOMMENDATION')),
    CONSTRAINT chk_research_consents_end CHECK (
        (ended_at IS NULL AND end_reason IS NULL)
        OR (ended_at IS NOT NULL AND end_reason IN ('USER', 'LAPSED')))
);

CREATE INDEX idx_research_consents_user   ON research_consents (user_id, purpose, ended_at);
CREATE INDEX idx_research_consents_active ON research_consents (purpose, ended_at);

-- 끝난 주마다 한 번만 만들고 다시 계산하지 않는다. 사용자 식별자는 두지 않는다.
-- contributors 는 5 단위로 내린 인원이다. 보여 줄 수 없는 항목은 contributors 와 mean_value 가 모두 NULL 이며
-- 이유와 실제 인원은 저장하지 않는다.
CREATE TABLE IF NOT EXISTS research_reports (
    purpose             VARCHAR(16)    NOT NULL,
    week_start          DATE           NOT NULL,
    metric              VARCHAR(48)    NOT NULL,
    unit                VARCHAR(16)    NOT NULL,
    contributors        INT,
    mean_value          DECIMAL(10,2),
    notice_version      VARCHAR(32)    NOT NULL,
    dictionary_version  VARCHAR(32)    NOT NULL,
    created_at          DATETIME(6)    NOT NULL,
    PRIMARY KEY (purpose, week_start, metric),
    CONSTRAINT chk_research_reports_cohort CHECK (
        (contributors IS NULL AND mean_value IS NULL)
        OR (contributors >= 10 AND mean_value IS NOT NULL))
);
