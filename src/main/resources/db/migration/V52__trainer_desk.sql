-- V52__trainer_desk.sql
-- 트레이너 데스크: 매주 반복하는 PT 제안 묶음, 코드 없이 보내는 루틴, 트레이너만 보는 메모
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 새 테이블만 만들고 기존 행은 바꾸지 않는다. created_at 같은 시각은 애플리케이션이 UTC 로 기록한다.
-- 모든 행은 연결(V15) 하나에 묶이고 연결이 지워질 때 함께 지워진다. 탈퇴 정리와 샌드박스 초기화는 이 FK 를 따른다.
-- 연결이 끝났는지는 여기에 저장하지 않는다. 요청마다 연결, 승인(V20), 동의를 다시 확인한다.
-- request_id 는 화면이 동작마다 만드는 번호다. 같은 번호의 재요청이 두 번 저장되지 않게 한다.

-- 한 번에 만든 반복 제안. 수업 자체는 V24 의 일정이고, 여기에는 무엇을 요청했는지만 남긴다.
CREATE TABLE IF NOT EXISTS trainer_desk_series (
    series_id     CHAR(36)     NOT NULL,
    link_id       CHAR(36)     NOT NULL,
    request_id    CHAR(36)     NOT NULL,
    -- 요청 내용의 SHA-256. 같은 번호로 다른 내용을 보낸 요청을 가려낸다.
    request_hash  CHAR(64)     NOT NULL,
    created_at    DATETIME(3)  NOT NULL,
    PRIMARY KEY (series_id),
    CONSTRAINT uq_trainer_desk_series_request UNIQUE (link_id, request_id),
    CONSTRAINT fk_trainer_desk_series_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE
);

-- appointment_id 는 V24 소유라 FK 를 걸지 않는다. V24 의 행도 같은 연결을 따라 지워지므로 남는 행이 없다.
CREATE TABLE IF NOT EXISTS trainer_desk_series_lessons (
    series_id       CHAR(36)  NOT NULL,
    appointment_id  CHAR(36)  NOT NULL,
    PRIMARY KEY (series_id, appointment_id),
    CONSTRAINT uq_trainer_desk_series_lessons_appointment UNIQUE (appointment_id),
    CONSTRAINT fk_trainer_desk_series_lessons_series
        FOREIGN KEY (series_id) REFERENCES trainer_desk_series (series_id) ON DELETE CASCADE
);

-- 트레이너가 보낸 루틴. payload 는 보낼 때의 내용이고 회원에게 보여도 되는 부분만 있다(제목, 메모, 무게 없음).
-- 회원이 저장해야 회원의 루틴(copied_final_id)이 생긴다. 두 루틴 ID 는 V1 소유이고 주인이 지울 수 있어 FK 를 걸지 않는다.
CREATE TABLE IF NOT EXISTS trainer_desk_deliveries (
    delivery_id        CHAR(36)     NOT NULL,
    link_id            CHAR(36)     NOT NULL,
    request_id         CHAR(36)     NOT NULL,
    source_final_id    CHAR(36)     NOT NULL,
    payload            TEXT         NOT NULL,
    exercise_count     SMALLINT     NOT NULL,
    estimated_minutes  INT          NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    version            BIGINT       NOT NULL,
    copied_final_id    CHAR(36),
    created_at         DATETIME(3)  NOT NULL,
    decided_at         DATETIME(3),
    PRIMARY KEY (delivery_id),
    CONSTRAINT uq_trainer_desk_deliveries_request UNIQUE (link_id, request_id),
    CONSTRAINT fk_trainer_desk_deliveries_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE,
    -- 회원이 저장한 것에만 사본이 있다.
    CONSTRAINT chk_trainer_desk_deliveries_status CHECK (
        (status = 'PENDING' AND copied_final_id IS NULL AND decided_at IS NULL)
        OR (status = 'ACCEPTED' AND copied_final_id IS NOT NULL AND decided_at IS NOT NULL)
        OR (status IN ('DECLINED', 'WITHDRAWN') AND copied_final_id IS NULL AND decided_at IS NOT NULL))
);

CREATE INDEX idx_trainer_desk_deliveries_link ON trainer_desk_deliveries (link_id, created_at);

-- 트레이너만 보는 메모. 회원에게 주는 응답과 AI 요청 어디에도 넣지 않는다.
CREATE TABLE IF NOT EXISTS trainer_desk_notes (
    note_id     CHAR(36)       NOT NULL,
    link_id     CHAR(36)       NOT NULL,
    request_id  CHAR(36)       NOT NULL,
    body        VARCHAR(2000)  NOT NULL,
    version     BIGINT         NOT NULL,
    created_at  DATETIME(3)    NOT NULL,
    updated_at  DATETIME(3)    NOT NULL,
    PRIMARY KEY (note_id),
    CONSTRAINT uq_trainer_desk_notes_request UNIQUE (link_id, request_id),
    CONSTRAINT fk_trainer_desk_notes_link
        FOREIGN KEY (link_id) REFERENCES trainer_links (link_id) ON DELETE CASCADE
);

CREATE INDEX idx_trainer_desk_notes_link ON trainer_desk_notes (link_id, updated_at);
