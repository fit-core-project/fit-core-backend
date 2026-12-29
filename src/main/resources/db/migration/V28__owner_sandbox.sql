-- V28__owner_sandbox.sql
-- 소유자 전용 샌드박스의 합성 계정 표시. 소유자마다 트레이너 하나와 회원 둘이다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 두 컬럼이 모두 NULL 이면 실제 계정이다. 기존 계정은 바꾸지 않는다.
-- 표시를 계정 행에 두어 표시만 사라지거나 합성 계정이 실제 계정으로 바뀌는 일이 없게 한다.
-- 소유자로 가는 FK 는 두지 않는다. 소유자 탈퇴 정리(WithdrawnUserDataPurger)를 막거나 기록을 남긴 채 계정만 지울 수 있다.

ALTER TABLE user_profiles ADD COLUMN sandbox_owner_id CHAR(36);
ALTER TABLE user_profiles ADD COLUMN sandbox_persona  VARCHAR(16);

-- 소유자마다 종류별로 하나. 실제 계정은 NULL 이라 중복으로 보지 않는다.
ALTER TABLE user_profiles
    ADD CONSTRAINT uq_user_sandbox_persona UNIQUE (sandbox_owner_id, sandbox_persona);

-- 합성 계정은 관리자가 될 수 없고 종류와 역할이 늘 같다.
ALTER TABLE user_profiles
    ADD CONSTRAINT chk_user_sandbox CHECK (
        (sandbox_owner_id IS NULL AND sandbox_persona IS NULL)
        OR (sandbox_owner_id IS NOT NULL AND sandbox_persona IS NOT NULL
            AND ((sandbox_persona = 'TRAINER' AND account_role = 'TRAINER')
                OR (sandbox_persona IN ('MEMBER_1', 'MEMBER_2') AND account_role = 'MEMBER')))
    );
