-- V27__signup_agreements.sql
-- 이용약관과 개인정보 처리방침에 본인이 직접 동의한 기록
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 행 없음 = 미동의. 기존 회원의 행은 만들지 않는다. 다시 동의해도 처음 동의한 시각을 그대로 둔다.
-- 트레이너 기능의 목적별 동의(V17), 건강정보, 공유, AI 분석 동의와는 별개이며 서로 대신하지 않는다.
-- 이메일이 아니라 user_id 에 묶는다. 탈퇴 후 같은 이메일로 다시 가입한 계정은 새로 동의해야 한다.
-- 사용자 FK 는 ON DELETE CASCADE: 탈퇴 데이터 정리 때 함께 지운다.
-- accepted_at 은 애플리케이션이 UTC 로 기록한다. IP, 이름, 이메일 컬럼은 두지 않는다.

CREATE TABLE IF NOT EXISTS signup_agreements (
    user_id          CHAR(36)     NOT NULL,
    terms_version    VARCHAR(32)  NOT NULL,
    privacy_version  VARCHAR(32)  NOT NULL,
    accepted_at      DATETIME(6)  NOT NULL,
    PRIMARY KEY (user_id, terms_version, privacy_version),
    CONSTRAINT fk_signup_agreements_user
        FOREIGN KEY (user_id) REFERENCES user_profiles (user_id) ON DELETE CASCADE
);
