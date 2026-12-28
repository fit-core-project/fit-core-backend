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

    /**
     * For the membership module, which alone opens links. ID only and unlocked: follow with findForUpdateById.
     * Locking by pair would take InnoDB's unique index before the row, the reverse of a disconnect, and deadlock
     * with it.
     */
    @Query("select l.id from TrainerLinkEntity l where l.trainerId = :trainerId and l.memberId = :memberId"
        + " and l.revokedAt is null")
    Optional<String> findOpenId(@Param("trainerId") String trainerId, @Param("memberId") String memberId);

    /** ID only and unlocked, for a lock that has to be taken before the link itself. Proves nothing about access. */
    @Query("select l.memberId from TrainerLinkEntity l where l.id = :id"
        + " and (l.trainerId = :party or l.memberId = :party)")
    Optional<String> findMemberIdForParty(@Param("id") String id, @Param("party") String party);

    /** Links nobody has cut. The caller still has to check both accounts. */
    @Query("select l from TrainerLinkEntity l where l.revokedAt is null"
        + " and (l.trainerId = :userId or l.memberId = :userId) order by l.createdAt desc, l.id")
    List<TrainerLinkEntity> findOpenByUserId(@Param("userId") String userId);
}
