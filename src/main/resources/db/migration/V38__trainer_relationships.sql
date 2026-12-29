-- V38__trainer_relationships.sql
-- 연결 일시 중지(trainer_links.paused_at)와 회원이 승인한 트레이너 변경(trainer_memberships.transfer_link_id)
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 시각은 애플리케이션이 UTC 로 기록한다.
-- 기존 행은 바꾸지 않는다. 이미 트레이너가 여럿인 회원이 있을 수 있어 회원별 고유 키도 만들지 않는다.
-- 회원마다 트레이너 한 명인지는 MembershipStore 가 회원 계정을 잠근 뒤 확인한다.

-- NULL 이면 중지하지 않은 연결. 중지해도 active_marker 는 1 이므로 active_marker 만 보고 열람을 허락하면 안 된다.
ALTER TABLE trainer_links ADD COLUMN paused_at TIMESTAMP(6) NULL DEFAULT NULL;

-- 이 신청이 승인되면 끝내도 된다고 회원이 직접 승인한 지금의 연결. NULL 이면 승인한 적이 없다.
-- 그 연결이 아직 회원의 하나뿐인 연결인지는 승인할 때 다시 확인하므로 FK 를 걸지 않는다.
ALTER TABLE trainer_memberships ADD COLUMN transfer_link_id CHAR(36) NULL;
