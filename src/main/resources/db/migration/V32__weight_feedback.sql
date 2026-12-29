-- V32__weight_feedback.sql
-- 중량 추천과 실제 결과, 분석 동의, 주간 익명 집계
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 애플리케이션이 UTC 로 기록하고, week_start 는 KST 월요일이다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리 때 함께 지운다.

-- 행 없음 = 미동의. 다른 동의(V17, V27)와는 별개이며 서로 대신하지 않는다.
-- access_epoch 가 계정의 지금 값과 다르면 효력이 없다. changed_at 은 지금 상태가 시작된 시각이다.
CREATE TABLE IF NOT EXISTS weight_analytics_consents (
    user_id       CHAR(36)     NOT NULL,
    enabled       TINYINT(1)   NOT NULL,
    access_epoch  BIGINT       NOT NULL,
    changed_at    DATETIME(3)  NOT NULL,
    PRIMARY KEY (user_id),
    CONSTRAINT fk_weight_analytics_consents_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);

-- 추천할 때의 값 그대로. 추천에 쓴 최근 기록과 근거 문구는 건강정보가 섞일 수 있어 남기지 않는다.
-- weight_kg 가 NULL 이면 중량을 제안하지 않은 추천이다.
-- equipment_id 는 헬스장 장비 모듈 소유 식별자다. 장비를 지워도 지난 결과를 남기도록 FK 를 걸지 않는다.
CREATE TABLE IF NOT EXISTS weight_recommendations (
    recommendation_id  CHAR(36)      NOT NULL,
    user_id            CHAR(36)      NOT NULL,
    exercise_id        VARCHAR(128)  NOT NULL,
    equipment_id       VARCHAR(64),
    set_index          INT,
    weight_kg          DECIMAL(6,2),
    min_reps           INT,
    max_reps           INT,
    confidence         VARCHAR(16),
    exploration        TINYINT(1)    NOT NULL,
    blocked            TINYINT(1)    NOT NULL,
    engine_version     VARCHAR(64)   NOT NULL,
    created_at         DATETIME(3)   NOT NULL,
    PRIMARY KEY (recommendation_id),
    CONSTRAINT fk_weight_recommendations_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE,
    CONSTRAINT chk_weight_recommendations_values CHECK (
        weight_kg >= 0 AND set_index >= 1 AND min_reps >= 0 AND max_reps >= min_reps),
    CONSTRAINT chk_weight_recommendations_confidence CHECK (confidence IN ('HIGH', 'MEDIUM', 'LOW'))
);

-- 추천 하나에 결과 하나. recorded_at 은 처음 기록한 시각이며 나중에 실제 값을 채워도 바뀌지 않는다.
CREATE TABLE IF NOT EXISTS weight_feedback (
    recommendation_id  CHAR(36)     NOT NULL,
    decision           VARCHAR(16)  NOT NULL,
    actual_weight_kg   DECIMAL(6,2),
    actual_reps        INT,
    actual_rir         DECIMAL(3,1),
    failed             TINYINT(1),
    form_issue         TINYINT(1),
    pain               TINYINT(1),
    reason             VARCHAR(1000),
    set_type           VARCHAR(16),
    rest_seconds       INT,
    stop_reason        VARCHAR(1000),
    recorded_at        DATETIME(3)  NOT NULL,
    PRIMARY KEY (recommendation_id),
    CONSTRAINT fk_weight_feedback_recommendation
        FOREIGN KEY (recommendation_id) REFERENCES weight_recommendations (recommendation_id) ON DELETE CASCADE,
    CONSTRAINT chk_weight_feedback_decision CHECK (decision IN ('ACCEPTED', 'MODIFIED', 'REJECTED')),
    CONSTRAINT chk_weight_feedback_set_type CHECK (
        set_type IN ('WORKING', 'WARMUP', 'DROP', 'ASSISTED', 'FORCED'))
);

CREATE INDEX idx_weight_feedback_recorded ON weight_feedback (recorded_at);

-- 동의한 회원이 기준 인원 이상 모인 주의 합계. 사용자, 운동, 장비, 메모는 저장하지 않는다.
CREATE TABLE IF NOT EXISTS weight_feedback_weekly (
    week_start              DATE         NOT NULL,
    engine_version          VARCHAR(64)  NOT NULL,
    result_count            BIGINT       NOT NULL,
    adopted                 BIGINT       NOT NULL,
    modified                BIGINT       NOT NULL,
    rejected                BIGINT       NOT NULL,
    target_met              BIGINT       NOT NULL,
    too_light               BIGINT       NOT NULL,
    too_heavy               BIGINT       NOT NULL,
    failures                BIGINT       NOT NULL,
    mean_absolute_error_kg  DECIMAL(6,2),
    PRIMARY KEY (week_start, engine_version)
);
