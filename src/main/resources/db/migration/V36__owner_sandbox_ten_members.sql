-- V36__owner_sandbox_ten_members.sql
-- 소유자 샌드박스의 합성 회원을 둘에서 열까지 늘릴 수 있게 한다. 계정은 만들지 않는다. 소유자의 POST 가 만든다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- V28 의 CHECK 를 더 넓은 것으로 바꿀 뿐이라 기존 행은 모두 그대로 통과하고, 어떤 행도 바꾸지 않는다.
-- 새 CHECK 를 먼저 더해 제약이 없는 순간이 없게 한다. 컬럼 길이(16)와 유일 제약은 그대로 충분하다.

ALTER TABLE user_profiles
    ADD CONSTRAINT chk_user_sandbox_persona CHECK (
        (sandbox_owner_id IS NULL AND sandbox_persona IS NULL)
        OR (sandbox_owner_id IS NOT NULL AND sandbox_persona IS NOT NULL
            AND ((sandbox_persona = 'TRAINER' AND account_role = 'TRAINER')
                OR (sandbox_persona IN ('MEMBER_1', 'MEMBER_2', 'MEMBER_3', 'MEMBER_4', 'MEMBER_5', 'MEMBER_6',
                                        'MEMBER_7', 'MEMBER_8', 'MEMBER_9', 'MEMBER_10')
                    AND account_role = 'MEMBER')))
    );

ALTER TABLE user_profiles DROP CONSTRAINT chk_user_sandbox;
