package com.fitcore.api.domain.weight.trainer;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.share.TrainerShares;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.Sharing;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionStore.Permission;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 중량 처방 허락의 단일 확인 지점. 회원이 켠 허락, 지금 유효한 연결, 그때의 공유 동의, 살아 있는 운동 공유가 모두 있어야 한다.
 * 결과를 저장하지 않으므로 어느 하나를 끝내면 다음 요청부터 막힌다.
 *
 * <p>공유 동의(V16)를 끝냈다가 다시 하면 다른 동의라 이전 허락은 살아나지 않는다. 동의는 그대로 두고 운동 공유만 모두 끝낸
 * 동안에는 막혀 있다가, 회원이 같은 트레이너에게 운동을 다시 공유하면 이어진다.
 *
 * <p>읽기 확인에는 트랜잭션을 걸지 않는다. TrainerShares.active 는 끝난 공유를 발견하면 정리한 상태를 커밋해야 하므로,
 * 읽기 전용이거나 404 로 되돌아갈 트랜잭션에 묶이면 안 된다.
 *
 * <p>fit.trainer.enabled 가 꺼져 있어도 빈은 있다. 그동안 유효한 연결이 없어 모두 막히지만 끄는 일은 할 수 있다.
 */
@Component
class WeightTrainerPermissions {
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerShares shares;
    private final WeightPrescriptionStore store;
    private final TransactionTemplate writes;

    WeightTrainerPermissions(SecurityUtils securityUtils, TrainerAccess access, TrainerLinks links, TrainerShares shares,
                             WeightPrescriptionStore store, PlatformTransactionManager transactionManager) {
        this.securityUtils = securityUtils;
        this.access = access;
        this.links = links;
        this.shares = shares;
        this.store = store;
        this.writes = new TransactionTemplate(transactionManager);
        // REPEATABLE READ 면 잠금을 기다린 뒤에도 MariaDB 가 예전 값을 준다.
        this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    // ---- 회원 ----

    Sharing sharing() {
        return own().map(permission -> new Sharing(true, permission.trainerId(), permission.linkId())).orElse(Sharing.OFF);
    }

    /** 로그인한 회원이 켠, 지금 유효한 허락. 트레이너로 로그인했거나 켜지 않았으면 비어 있다. */
    Optional<Permission> own() {
        return store.permission(securityUtils.getCurrentUserId()).filter(this::live);
    }

    /**
     * 이미 유효한 같은 허락이면 그대로 둔다. 다른 트레이너로 바꾸거나 무효가 된 허락을 다시 켜면 이전 허락과 그 처방은 지운다.
     *
     * @param trainerOrLinkId 트레이너의 계정 ID 나 그 트레이너와의 linkId. null 이면 연결된 트레이너가 한 명일 때만 그 사람으로 정한다.
     */
    Sharing enable(String trainerOrLinkId) {
        String memberId = securityUtils.getCurrentUserId();
        access.requireMember(memberId);
        String linkId = chooseLink(memberId, trainerOrLinkId);
        String consentId = store.shareConsentId(linkId).orElseThrow(WeightSharingException::workoutShareRequired);
        Permission wanted = new Permission(UUID.randomUUID().toString(), memberId, links.trainerId(linkId), linkId, consentId);
        String shareId = workoutShare(wanted).orElseThrow(WeightSharingException::workoutShareRequired);
        writes.executeWithoutResult(status -> {
            store.lockSharing(wanted, shareId);
            store.lockPermission(memberId);
            if (!live(wanted)) {
                throw WeightSharingException.workoutShareRequired();
            }
            boolean unchanged = store.permission(memberId)
                .filter(current -> current.linkId().equals(linkId) && current.shareConsentId().equals(consentId))
                .isPresent();
            if (!unchanged) {
                store.deletePermission(memberId);
                store.insert(wanted);
            }
        });
        return new Sharing(true, wanted.trainerId(), wanted.linkId());
    }

    /** 로그인만 본다. 기능이 꺼졌거나, 연결이 끝났거나, 역할이 바뀌었거나, 켠 적이 없어도 늘 성공한다. */
    Sharing disable() {
        store.deletePermission(securityUtils.getCurrentUserId());
        return Sharing.OFF;
    }

    // ---- 트레이너 ----

    /**
     * 로그인한 트레이너가 이 회원의 허락을 받았는지. 없는 회원, 남의 회원, 켜지 않은 회원, 방금 철회한 회원을 구분하지 않고
     * 404 로 답한다. 상대가 맞는지 먼저 봐서 다른 사람의 요청이 이 회원의 공유 상태를 건드리지 못하게 한다.
     */
    Permission requireTrainer(String memberId) {
        String trainerId = securityUtils.getCurrentUserId();
        return store.permission(memberId)
            .filter(permission -> permission.trainerId().equals(trainerId))
            .filter(this::live)
            .orElseThrow(WeightTrainerPermissions::denied);
    }

    /**
     * 쓰기 전용 확인. 철회가 바꾸는 행을 커밋까지 잠근 뒤 권한을 다시 본다. 먼저 끝난 철회는 여기서 404 가 되고, 나중에 온
     * 철회는 이 쓰기가 끝난 뒤에 커밋된다. 당사자가 아닌 사람이 남의 행을 잠그지 못하게 먼저 한 번 확인한다.
     */
    <T> T writeAsTrainer(String memberId, Function<Permission, T> write) {
        Permission seen = requireTrainer(memberId);
        String shareId = workoutShare(seen).orElseThrow(WeightTrainerPermissions::denied);
        return writes.execute(status -> {
            store.lockSharing(seen, shareId);
            store.lockPermission(memberId);
            if (!requireTrainer(memberId).equals(seen)) {
                throw denied();
            }
            return write.apply(seen);
        });
    }

    // ---- 확인 ----

    /** 연결은 역할, 정지, epoch, 승인, SERVICE 동의를, 공유는 공유 동의와 민감정보 동의, 기한, 원본 변경을 함께 본다. */
    private boolean live(Permission permission) {
        return links.active(permission.linkId()) && workoutShare(permission).isPresent();
    }

    /** 허락할 때의 동의에 딸린 공유만 찾으므로, 하나라도 유효하면 그 동의가 지금도 이 연결의 동의다. */
    private Optional<String> workoutShare(Permission permission) {
        return store.workoutShareIds(permission.shareConsentId()).stream()
            .filter(shareId -> shares.active(permission.linkId(), shareId)).findFirst();
    }

    /**
     * 본인의 유효한 연결 중에서만 고르므로 남의 연결이나 끝난 연결의 ID 는 없는 값과 같다. 트레이너의 계정 ID 는 연결 하나에
     * 하나뿐이고, 한 연결의 ID 가 다른 트레이너의 계정 ID 와 같으면 둘 다 후보가 되어 정하지 않는다.
     */
    private String chooseLink(String memberId, String trainerOrLinkId) {
        List<String> candidates = links.activeLinkIds(memberId).stream()
            .filter(linkId -> links.memberId(linkId).equals(memberId))
            .filter(linkId -> trainerOrLinkId == null || linkId.equals(trainerOrLinkId)
                || links.trainerId(linkId).equals(trainerOrLinkId)).toList();
        if (candidates.isEmpty()) {
            throw denied();
        }
        if (candidates.size() > 1) {
            throw WeightSharingException.trainerRequired();
        }
        return candidates.getFirst();
    }

    /** 식별자나 이유를 담지 않는다. 다른 컨트롤러에서 불러도 전역 처리기가 상태 코드만 있는 안전한 응답으로 바꾼다. */
    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
