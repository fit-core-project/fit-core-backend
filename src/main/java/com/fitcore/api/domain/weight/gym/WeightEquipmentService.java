package com.fitcore.api.domain.weight.gym;

import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.trainer.share.TrainerShares;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 헬스장 장비의 등록, 선택, 트레이너 공유. 쓰는 사람은 언제나 로그인한 본인이고 남의 장비는 없는 장비와 똑같이 404 다.
 *
 * <p>쓰기는 READ_COMMITTED. MariaDB 기본값에서는 계정 잠금을 기다린 뒤에도 앞 요청이 바꾼 선택이 보이지 않는다.
 */
@Service
@RequiredArgsConstructor
public class WeightEquipmentService {
    static final int MAX_PER_USER = 200;

    private final SecurityUtils securityUtils;
    private final TrainerMemberships memberships;
    private final TrainerLinks links;
    private final TrainerShares shares;
    private final WeightEquipmentStore store;

    public List<WeightEquipment> list() {
        return store.list(securityUtils.getCurrentUserId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WeightEquipment create(WeightEquipmentRequest request) {
        WeightEquipment created = request.toEquipment(UUID.randomUUID().toString(), null);
        String userId = lockOwner();
        if (store.count(userId) >= MAX_PER_USER) throw new ResponseStatusException(HttpStatus.CONFLICT);
        store.insert(userId, created);
        return created;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WeightEquipment update(String id, WeightEquipmentRequest request) {
        String userId = lockOwner();
        WeightEquipment changed = request.toEquipment(id, find(userId, id));
        store.update(userId, changed);
        return changed;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WeightEquipment select(String id) {
        String userId = lockOwner();
        WeightEquipment found = find(userId, id);
        WeightEquipment selected = new WeightEquipment(found.id(), found.gymName(), found.alias(), found.exerciseId(),
            found.unitKg(), found.weightsKg(), true, found.sharedWithTrainer(), found.unit());
        store.update(userId, selected);
        return selected;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(String id) {
        if (!store.delete(lockOwner(), id)) throw notFound();
    }

    /**
     * 로그인한 본인이 이 운동에 쓰는 장비. 다른 weight 모듈이 쓴다. 키는 {@link WeightEquipment} 의 필드와 같고,
     * unitKg 는 BigDecimal, weightsKg 는 오름차순 List&lt;BigDecimal&gt; 이다. unit 이 null 이면 단위를 모르는 장비이므로
     * KG 로 보고 계산하지 않는다.
     *
     * @param equipmentId null 이면 지금 고른 장비. 고른 것이 없으면 빈 맵
     * @throws BusinessException NOT_FOUND 없거나 남의 것이거나 다른 운동의 장비. 빈 맵으로 답하면 부르는 쪽이 장비의 중량
     *     제한 없이 계산을 이어 간다.
     */
    public Map<String, Object> current(String exerciseId, String equipmentId) {
        String userId = securityUtils.getCurrentUserId();
        if (equipmentId == null) {
            return store.selected(userId, exerciseId).map(WeightEquipment::toMap).orElseGet(Map::of);
        }
        WeightEquipment found = find(userId, equipmentId);
        if (!found.exerciseId().equals(exerciseId)) throw notFound();
        return found.toMap();
    }

    /**
     * 로그인한 본인이 이 운동을 한 손 무게나 보조 무게로 재는 장비로도 하는지. 운동 기록에는 장비가 없으므로, 그렇다면 기록에 적힌
     * kg 이 전체 무게라고 볼 수 없다.
     */
    public boolean measuredInOtherUnits(String exerciseId) {
        return store.countOtherUnits(securityUtils.getCurrentUserId(), exerciseId) > 0;
    }

    /**
     * 로그인한 트레이너가 보는 회원의 장비. 회원이 직접 공유를 켠 것만 나온다.
     *
     * <p>읽은 뒤에 권한을 다시 확인한다. 그 사이 끝난 연결이나 공유의 장비는 이미 읽었어도 내보내지 않는다. 트랜잭션으로
     * 묶으면 MariaDB 에서 두 확인이 같은 시점을 보고, 끝난 공유를 정리하는 TrainerShares 의 쓰기도 막히므로 묶지 않는다.
     */
    public List<WeightEquipment> sharedBy(String memberId) {
        String trainerId = securityUtils.getCurrentUserId();
        String linkId = requireWorkoutShare(trainerId, memberId);
        List<WeightEquipment> shared = store.listShared(memberId);
        if (!linkId.equals(requireWorkoutShare(trainerId, memberId))) throw denied();
        return shared;
    }

    /** 승인된 연결과 지금 유효한 운동 공유가 모두 있어야 한다. 무엇이 없는지는 알리지 않고 없는 회원과 똑같이 403 이다. */
    private String requireWorkoutShare(String trainerId, String memberId) {
        String linkId = memberships.requireApprovedLink(trainerId, memberId);
        if (!links.active(linkId)
            || store.workoutShareIds(linkId).stream().noneMatch(shareId -> shares.active(linkId, shareId))) {
            throw denied();
        }
        return linkId;
    }

    private String lockOwner() {
        String userId = securityUtils.getCurrentUserId();
        if (!store.lockAccount(userId)) throw new BusinessException(ErrorCode.UNAUTHORIZED_ACCESS);
        return userId;
    }

    private WeightEquipment find(String userId, String id) {
        return store.find(userId, id).orElseThrow(WeightEquipmentService::notFound);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.ACCESS_DENIED);
    }
}
