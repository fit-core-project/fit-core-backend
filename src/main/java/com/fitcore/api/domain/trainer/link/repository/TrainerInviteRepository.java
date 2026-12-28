package com.fitcore.api.domain.trainer.link.repository;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.fitcore.api.domain.trainer.link.entity.TrainerInviteEntity;

public interface TrainerInviteRepository extends JpaRepository<TrainerInviteEntity, String> {
    Optional<TrainerInviteEntity> findByCodeHash(String codeHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<TrainerInviteEntity> findForUpdateByCodeHash(String codeHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<TrainerInviteEntity> findForUpdateByIdAndTrainerId(String id, String trainerId);

    List<TrainerInviteEntity> findTop100ByTrainerIdOrderByCreatedAtDesc(String trainerId);

    /**
     * Serializes one member's accepts without loading the profile entity, whose JSON columns
     * Hibernate could write back. Empty when the account is gone.
     */
    @Query(value = "SELECT 1 FROM user_profiles WHERE user_id = :userId AND is_deleted = 0 FOR UPDATE",
        nativeQuery = true)
    List<Integer> lockUser(@Param("userId") String userId);

    /**
     * [id, FinalRoutinePayload] of a routine this user owns. A projection, so the trainer's original
     * never becomes a managed entity in a member's transaction.
     */
    @Query("select f.id, f.finalRoutinePayload from RoutineFinalEntity f where f.id = :finalId and f.userId = :ownerId")
    List<Object[]> findOwnedRoutine(@Param("finalId") String finalId, @Param("ownerId") String ownerId);
}
