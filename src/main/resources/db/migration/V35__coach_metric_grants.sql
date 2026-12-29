-- V35__coach_metric_grants.sql
-- 회원이 연결 하나에 따로 켠 코치 도우미 공유(체성분 추세, 오늘의 영양 목표)
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 애플리케이션이 UTC 로 기록한다.
-- 기존 연결과 V16 공유 동의에서 옮기거나 짐작해 만드는 행은 없다(행 없음 = 꺼짐). 둘 다 끄면 행을 지운다.
-- 행이 있다는 것만으로는 유효하지 않다. 부를 때마다 연결(V15, V20), 민감정보 동의(V17), 샌드박스 소유자(V28), 기한을 다시 확인한다.
-- 연결이 저장한 양쪽 epoch 가 어긋나면 연결이 끝나고 다시 열리지 않으므로 여기에 또 두지 않는다.
-- 사용자 식별자를 두지 않는다. 탈퇴 정리와 샌드박스 초기화는 연결을 지우며 이 행도 함께 지운다.

CREATE TABLE IF NOT EXISTS trainer_coach_metric_grants (
    link_id            CHAR(36)     NOT NULL,
    -- 저장할 때마다 새로 만드는 임의 값
    revision           CHAR(36)     NOT NULL,
    body_trend         TINYINT(1)   NOT NULL,
    nutrition_targets  TINYINT(1)   NOT NULL,
    notice_version     VARCHAR(32)  NOT NULL,
    -- 저장할 때의 V17 민감정보 동의 세대. 철회한 뒤 다시 동의하면 달라진다.
    sensitive_epoch    BIGINT       NOT NULL,
    -- 저장할 때의 샌드박스 소유자 epoch. 실제 계정끼리의 연결이면 NULL
    owner_epoch        BIGINT,
    granted_at         DATETIME     NOT NULL,
    expires_at         DATETIME     NOT NULL,
    PRIMARY KEY (link_id),
    CONSTRAINT fk_trainer_coach_metric_grants_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE,
    CONSTRAINT chk_trainer_coach_metric_grants_any CHECK (body_trend = 1 OR nutrition_targets = 1),
    CONSTRAINT chk_trainer_coach_metric_grants_period CHECK (granted_at < expires_at)
);
