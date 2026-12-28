package com.fitcore.api.domain.trainer.link;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * Active trainer-member links for the other trainer modules. Every call re-reads the link and checks that both
 * accounts still hold their role in the epoch the link was made in. The bean always exists so dependents can be
 * wired, but while fit.trainer.enabled is off no link is active.
 *
 * <p>This proves the connection only. It is not consent to read any member record.
 */
@Service
@Transactional(readOnly = true)
public class TrainerLinks {
    private final TrainerLinkRepository linkRepository;
    private final ObjectProvider<TrainerAccess> trainerAccess;
    private final boolean enabled;

    public TrainerLinks(TrainerLinkRepository linkRepository, ObjectProvider<TrainerAccess> trainerAccess,
                        @Value("${fit.trainer.enabled:false}") boolean enabled) {
        this.linkRepository = linkRepository;
        this.trainerAccess = trainerAccess;
        this.enabled = enabled;
    }

    public boolean active(String linkId) {
        return find(linkId).isPresent();
    }

    /** @throws BusinessException NOT_FOUND when the link is not active; an inactive link never yields an ID. */
    public String memberId(String linkId) {
        return find(linkId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)).getMemberId();
    }

    /** @throws BusinessException NOT_FOUND when the link is not active; an inactive link never yields an ID. */
    public String trainerId(String linkId) {
        return find(linkId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)).getTrainerId();
    }

    /** Newest first. */
    public List<String> activeLinkIds(String userId) {
        if (!enabled || userId == null) return List.of();
        return linkRepository.findOpenByUserId(userId).stream()
            .filter(this::isActive)
            .map(TrainerLinkEntity::getId)
            .toList();
    }

    private Optional<TrainerLinkEntity> find(String linkId) {
        if (!enabled || linkId == null) return Optional.empty();
        return linkRepository.findById(linkId).filter(this::isActive);
    }

    private boolean isActive(TrainerLinkEntity link) {
        TrainerAccess access = trainerAccess.getIfAvailable();
        return access != null && link.getRevokedAt() == null
            && access.activeTrainer(link.getTrainerId())
            && access.activeMember(link.getMemberId())
            && access.epoch(link.getTrainerId()) == link.getTrainerEpoch()
            && access.epoch(link.getMemberId()) == link.getMemberEpoch();
    }
}
