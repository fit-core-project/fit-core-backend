package com.fitcore.api.domain.trainer.share;

import java.util.Optional;
import java.util.OptionalLong;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;

/**
 * 다른 담당이 만드는 V14·V15·V17 컴포넌트에 묻는 유일한 곳. 기능이 꺼져 있거나 셋 중 하나라도 없으면 아무도 통과하지 못한다.
 * ObjectProvider 는 저쪽 빈이 조건부여도 기동되게 하고, 저쪽에서 TrainerShares 를 주입해도 순환하지 않게 한다.
 */
@Component
class ShareGate {
    private final boolean enabled;
    private final ObjectProvider<TrainerAccess> access;
    private final ObjectProvider<TrainerLinks> links;
    private final ObjectProvider<TrainerConsent> consent;

    ShareGate(@Value("${fit.trainer.enabled:false}") boolean trainerEnabled,
              @Value("${fit.trainer.sharing-enabled:false}") boolean sharingEnabled,
              ObjectProvider<TrainerAccess> access,
              ObjectProvider<TrainerLinks> links,
              ObjectProvider<TrainerConsent> consent) {
        this.enabled = trainerEnabled && sharingEnabled;
        this.access = access;
        this.links = links;
        this.consent = consent;
    }

    /** 지금 유효한 연결의 양쪽 당사자와 권한 세대. */
    record Parties(String linkId, String memberId, String trainerId, long memberEpoch, long trainerEpoch) {
    }

    boolean ready() {
        return enabled && access.getIfAvailable() != null && links.getIfAvailable() != null
            && consent.getIfAvailable() != null;
    }

    void requireMember(String userId) {
        if (!ready()) throw ShareException.notFound();
        access.getObject().requireMember(userId);
    }

    void requireTrainer(String userId) {
        if (!ready()) throw ShareException.notFound();
        access.getObject().requireTrainer(userId);
    }

    Optional<Parties> parties(String linkId) {
        if (!ready() || linkId == null || !linkId.matches(ShareContract.ID)) return Optional.empty();
        TrainerLinks current = links.getObject();
        TrainerAccess roles = access.getObject();
        if (!current.active(linkId)) return Optional.empty();
        String memberId = current.memberId(linkId);
        String trainerId = current.trainerId(linkId);
        if (memberId == null || trainerId == null || memberId.equals(trainerId)
            || !roles.activeMember(memberId) || !roles.activeTrainer(trainerId)) {
            return Optional.empty();
        }
        return Optional.of(new Parties(linkId, memberId, trainerId, roles.epoch(memberId), roles.epoch(trainerId)));
    }

    /** 지금 유효한 민감정보 동의의 세대. 동의하지 않았으면 비어 있다. 새 동의를 저장할 때만 쓴다. */
    OptionalLong sensitiveEpoch(String memberId) {
        return ready() ? consent.getObject().sensitiveEpoch(memberId) : OptionalLong.empty();
    }

    /** 저장해 둔 세대의 민감정보 동의가 끊기지 않고 이어지는지. 철회한 뒤 바로 다시 동의했어도 false 다. */
    boolean sensitiveAllowed(String memberId, long sensitiveEpoch) {
        return ready() && consent.getObject().sensitiveAllowed(memberId, sensitiveEpoch);
    }
}
