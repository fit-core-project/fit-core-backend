package com.fitcore.api.domain.weight.trainer;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.Prescription;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.PrescriptionRequest;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 트레이너가 회원의 운동마다 정하는 처방. 값을 지키고 보여 줄 뿐 중량을 계산하지 않는다.
 *
 * <p>누가 볼 수 있는지는 부를 때마다 {@link WeightTrainerPermissions} 가 DB 로 다시 확인한다.
 */
@Service
@RequiredArgsConstructor
public class WeightPrescriptionService {
    static final int MAX_PRESCRIPTIONS = 300;
    private static final int MAX_EXERCISE_ID = 128;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final WeightTrainerPermissions permissions;
    private final WeightPrescriptionStore store;
    private Clock clock = Clock.systemUTC();

    // ---- 다른 모듈이 쓰는 창구. 부르는 쪽 트랜잭션을 잠시 벗어나 확인한다. 그 안에서 보면 오래된 스냅샷이 방금 커밋된 철회를
    // 가릴 수 있고, 공유 확인이 실패했을 때 부르는 쪽의 저장까지 되돌아간다. ----

    /**
     * 로그인한 회원에게 지금 적용되는 처방. 키는 처방 응답과 같고, 정하지 않은 값은 null 이다. 켠 허락이 없거나 유효하지
     * 않거나 이 운동의 처방이 없으면 빈 Map 이다. 지난 디로드는 뺀다. 결과를 저장해 두고 쓰지 않는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> current(String exerciseId) {
        if (exerciseId == null) {
            return Map.of();
        }
        LocalDate today = LocalDate.now(clock.withZone(KST));
        return permissions.own()
            .flatMap(permission -> store.prescription(permission.id(), exerciseId))
            .map(prescription -> prescription.on(today)).filter(Prescription::useful).map(Prescription::toMap)
            .orElse(Map.of());
    }

    /**
     * 로그인한 사람이 지금 이 회원의 중량 기록을 볼 수 있는 트레이너가 아니면 404 예외. 기록을 읽기 바로 전에 요청마다 부른다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void requireTrainerRead(String memberId) {
        permissions.requireTrainer(memberId);
    }

    // ---- API ----

    List<Prescription> mine() {
        return permissions.own().map(permission -> store.prescriptions(permission.id())).orElse(List.of());
    }

    List<Prescription> ofMember(String memberId) {
        return store.prescriptions(permissions.requireTrainer(memberId).id());
    }

    /** 보낸 값으로 통째로 바꾼다. 보내지 않은 값은 정하지 않은 것이 된다. */
    Prescription save(String memberId, String exerciseId, PrescriptionRequest request) {
        Prescription prescription = prescription(exerciseId, request);
        return permissions.writeAsTrainer(memberId, permission -> {
            store.replace(permission.id(), prescription);
            if (store.countPrescriptions(permission.id()) > MAX_PRESCRIPTIONS) {
                throw WeightSharingException.limitReached();
            }
            return prescription;
        });
    }

    /** 이미 없어도 성공한다. */
    void delete(String memberId, String exerciseId) {
        permissions.writeAsTrainer(memberId, permission -> {
            store.deletePrescription(permission.id(), exerciseId);
            return null;
        });
    }

    private static Prescription prescription(String exerciseId, PrescriptionRequest request) {
        if (exerciseId.isBlank() || exerciseId.length() > MAX_EXERCISE_ID) {
            throw invalid();
        }
        Prescription prescription = new Prescription(exerciseId, request.weightKg(), Boolean.TRUE.equals(request.fixed()),
            request.maxWeightKg(), request.unitKg(), whole(request.minReps()), whole(request.maxReps()),
            request.targetRir(), date(request.deloadUntil()), request.deloadPercent(), text(request.note()));
        if (!prescription.useful() || prescription.contradictory()) {
            throw invalid();
        }
        return prescription;
    }

    private static Integer whole(BigDecimal value) {
        return value == null ? null : value.intValueExact();
    }

    private static LocalDate date(String value) {
        try {
            return value == null ? null : LocalDate.parse(value);
        } catch (DateTimeException e) {
            throw invalid();
        }
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }
}
