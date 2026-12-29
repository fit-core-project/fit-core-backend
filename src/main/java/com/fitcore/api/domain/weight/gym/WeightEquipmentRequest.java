package com.fitcore.api.domain.weight.gym;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 등록과 수정이 함께 쓰는 본문. 수정은 전체를 바꾼다. 중량의 범위와 자릿수는 운동 기록(workout_sets)과 같다.
 *
 * @param selected          생략하면 바꾸지 않는다. 새로 등록할 때는 고르지 않은 것으로 본다.
 * @param sharedWithTrainer JSON true 만 공유로 본다. Boolean 으로 받으면 "true" 나 1 도 true 로 바뀌므로 원래 값을 받는다.
 * @param unit              생략하거나 null 이면 새 장비는 KG 이고 있던 장비는 그대로다. 있던 장비의 단위와 다르면 409 다.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WeightEquipmentRequest(
    @NotBlank @Size(max = 100) String gymName,
    @NotBlank @Size(max = 100) String alias,
    @NotBlank @Size(max = 128) String exerciseId,
    @NotNull @DecimalMin("0.01") @DecimalMax("500") BigDecimal unitKg,
    @NotNull @Size(max = 200) List<@NotNull @DecimalMin("0.01") @DecimalMax("500") BigDecimal> weightsKg,
    Object selected,
    @NotNull Object sharedWithTrainer,
    @Pattern(regexp = "KG|PER_HAND_KG|ASSIST_KG", message = "unit must be KG, PER_HAND_KG, or ASSIST_KG") String unit
) {
    /** 단위를 보내지 않는 요청. */
    public WeightEquipmentRequest(String gymName, String alias, String exerciseId, BigDecimal unitKg,
                                  List<BigDecimal> weightsKg, Object selected, Object sharedWithTrainer) {
        this(gymName, alias, exerciseId, unitKg, weightsKg, selected, sharedWithTrainer, null);
    }

    /** @param current 저장된 장비. 새로 등록하면 null */
    WeightEquipment toEquipment(String id, WeightEquipment current) {
        // 이 장비로 남은 지난 기록의 뜻이 바뀌므로, 단위를 모르던 장비도 나중에 정하지 않는다. 새로 등록해야 한다.
        if (current != null && unit != null && !unit.equals(current.unit())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        String exercise = text(exerciseId);
        // 고른 상태는 운동마다 따로라서, 운동을 바꾸면 새 운동에서 고른 다른 장비를 밀어내지 않는다.
        boolean keep = current != null && current.selected() && current.exerciseId().equals(exercise);
        return new WeightEquipment(id, text(gymName), text(alias), exercise, kg(unitKg),
            weightsKg.stream().map(WeightEquipmentRequest::kg).distinct().sorted().toList(),
            selected == null ? keep : flag(selected), flag(sharedWithTrainer),
            current != null ? current.unit() : unit == null ? "KG" : unit);
    }

    /** 소수 둘째 자리까지. 뒤의 0 을 없애 같은 중량은 언제나 같은 값이 된다. */
    static BigDecimal kg(BigDecimal value) {
        BigDecimal plain = value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
        return plain.scale() < 0 ? plain.setScale(0) : plain;
    }

    /** NotBlank 는 전각 공백만 있는 값을 통과시킨다. */
    private static String text(String value) {
        String stripped = value.strip();
        if (stripped.isEmpty()) throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        return stripped;
    }

    private static boolean flag(Object value) {
        if (value instanceof Boolean flag) return flag;
        throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }

    @Override
    public String toString() {
        return "[redacted]";
    }
}
