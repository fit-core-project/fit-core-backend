-- V33__weight_recommendation_condition.sql
-- 추천을 요청할 때 회원이 직접 적은 수면 시간과 컨디션. 적지 않았으면 NULL 이고, 기존 추천도 모르는 값 그대로 NULL 이다.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- 건강정보다. 본인의 다음 추천에만 쓰고 결과 응답, 트레이너 화면, 분석과 주간 집계(V32)에는 넣지 않는다.
-- 체크인에서 읽은 값은 여기에 옮겨 적지 않는다.

ALTER TABLE weight_recommendations ADD COLUMN sleep_hours DECIMAL(4,2) NULL;
ALTER TABLE weight_recommendations ADD COLUMN readiness   VARCHAR(8)   NULL;
