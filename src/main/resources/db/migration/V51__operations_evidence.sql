-- V51__operations_evidence.sql
-- 백업과 복원 연습을 실제로 했다는 기록. ops/backup 의 스크립트가 만든 결과를 운영자가 넣고 서버는 읽기만 한다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 추가만 한다. 끝난 실행 하나가 한 행이며 실패도 남긴다. 시각은 모두 UTC.
-- 호스트 이름, 파일 경로, 실행한 사람, 회원 정보는 저장하지 않는다. 다른 표는 바꾸지 않는다.

CREATE TABLE IF NOT EXISTS operations_evidence (
    evidence_id        BIGINT       NOT NULL AUTO_INCREMENT,
    run_id             CHAR(36)     NOT NULL,   -- 스크립트가 실행마다 만드는 UUID. 같은 결과를 두 번 넣을 수 없다.
    kind               VARCHAR(16)  NOT NULL,
    succeeded          TINYINT(1)   NOT NULL,
    started_at         DATETIME     NOT NULL,
    finished_at        DATETIME     NOT NULL,
    archive_sha256     CHAR(64),                -- 복원 연습이면 복원한 백업 파일의 값
    archive_bytes      BIGINT,
    tables_checked     INT,
    tables_mismatched  INT,
    PRIMARY KEY (evidence_id),
    CONSTRAINT uq_operations_evidence_run UNIQUE (run_id),
    CONSTRAINT chk_operations_evidence_kind CHECK (kind IN ('BACKUP', 'RESTORE_DRILL')),
    CONSTRAINT chk_operations_evidence_succeeded CHECK (succeeded IN (0, 1)),
    CONSTRAINT chk_operations_evidence_period CHECK (finished_at >= started_at),
    -- 성공은 근거가 있어야 한다. 복원 연습은 모든 표의 건수가 맞아야 성공이다.
    CONSTRAINT chk_operations_evidence_proof CHECK (
        succeeded = 0
        OR (archive_sha256 IS NOT NULL AND archive_bytes IS NOT NULL AND archive_bytes > 0
            AND (kind = 'BACKUP'
                OR (tables_checked IS NOT NULL AND tables_checked > 0
                    AND tables_mismatched IS NOT NULL AND tables_mismatched = 0)))
    )
);

CREATE INDEX idx_operations_evidence_latest ON operations_evidence (kind, finished_at);
