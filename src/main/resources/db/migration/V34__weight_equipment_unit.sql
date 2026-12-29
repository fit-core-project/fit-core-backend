-- V34__weight_equipment_unit.sql
-- 장비에 적힌 unit_kg 와 weights_kg 가 무엇을 잰 kg 인지. KG 는 전체 무게, PER_HAND_KG 는 한 손 무게, ASSIST_KG 는 보조 무게.
-- 호환 대상: MariaDB (운영/로컬), H2 in MySQL mode (테스트)
-- NULL 은 모른다는 뜻이다. 이 열이 생기기 전의 장비는 단위를 물은 적이 없으므로 채우지 않는다.
-- 한 번 정한 단위는 바꾸지 않는다. 장비 ID 로 남은 지난 추천과 결과의 뜻이 함께 바뀌기 때문이다.

ALTER TABLE weight_equipment ADD COLUMN unit VARCHAR(16) NULL;
ALTER TABLE weight_equipment
    ADD CONSTRAINT chk_weight_equipment_unit CHECK (unit IN ('KG', 'PER_HAND_KG', 'ASSIST_KG'));
