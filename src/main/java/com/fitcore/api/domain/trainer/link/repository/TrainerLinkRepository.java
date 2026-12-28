package com.fitcore.api.domain.trainer.link.repository;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;

public interface TrainerLinkRepository extends JpaRepository<TrainerLinkEntity, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<TrainerLinkEntity> findForUpdateById(String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<TrainerLinkEntity> findForUpdateByTrainerIdAndMemberIdAndRevokedAtIsNull(String trainerId, String memberId);

    /** Links nobody has cut. The caller still has to check both accounts. */
    @Query("select l from TrainerLinkEntity l where l.revokedAt is null"
        + " and (l.trainerId = :userId or l.memberId = :userId) order by l.createdAt desc, l.id")
    List<TrainerLinkEntity> findOpenByUserId(@Param("userId") String userId);
}
