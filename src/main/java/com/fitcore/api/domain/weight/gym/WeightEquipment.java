package com.fitcore.api.domain.weight.gym;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * API 응답. 누구의 장비인지는 담지 않는다.
 *
 * @param unitKg    증량 단위
 * @param weightsKg 고를 수 있는 중량. 오름차순이고 중복이 없다. 목록 없이 단위만 등록했으면 비어 있다.
 * @param selected  이 운동에 지금 쓰는 장비. 운동마다 많아야 하나다.
 * @param unit      unitKg 와 weightsKg 가 무엇을 잰 kg 인지. KG, PER_HAND_KG, ASSIST_KG. 모르면 null 이고 KG 로 보지 않는다.
 */
public record WeightEquipment(
    String id, String gymName, String alias, String exerciseId, BigDecimal unitKg, List<BigDecimal> weightsKg,
    boolean selected, boolean sharedWithTrainer, String unit
) {
    /** 단위를 모르는 장비. */
    public WeightEquipment(String id, String gymName, String alias, String exerciseId, BigDecimal unitKg,
                           List<BigDecimal> weightsKg, boolean selected, boolean sharedWithTrainer) {
        this(id, gymName, alias, exerciseId, unitKg, weightsKg, selected, sharedWithTrainer, null);
    }

    /** 다른 weight 모듈에 넘기는 값. 키는 응답의 필드 이름과 같다. */
    Map<String, Object> toMap() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("id", id);
        values.put("gymName", gymName);
        values.put("alias", alias);
        values.put("exerciseId", exerciseId);
        values.put("unitKg", unitKg);
        values.put("weightsKg", weightsKg);
        values.put("selected", selected);
        values.put("sharedWithTrainer", sharedWithTrainer);
        values.put("unit", unit);
        return Collections.unmodifiableMap(values);
    }

    /** 다니는 헬스장이 들어 있다. Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 가린다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
