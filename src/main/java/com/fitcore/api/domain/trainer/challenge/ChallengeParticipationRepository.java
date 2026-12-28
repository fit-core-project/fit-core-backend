package com.fitcore.api.domain.trainer.challenge;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.fitcore.api.domain.user.enums.UserStatus;

public interface ChallengeParticipationRepository extends JpaRepository<ChallengeParticipation, String> {
    List<ChallengeParticipation> findByTrainerId(String trainerId);

    Optional<ChallengeParticipation> findByTrainerIdAndUserId(String trainerId, String userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ChallengeParticipation> findForUpdateByTrainerIdAndUserId(String trainerId, String userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ChallengeParticipation> findForUpdateByLinkIdAndUserId(String linkId, String userId);

    /** 탈퇴한 계정은 UserProfileEntity 의 @SoftDelete 로 빠진다. */
    @Query("SELECT u.userId FROM UserProfileEntity u WHERE u.userId IN :userIds AND u.status = :status")
    List<String> findAccountIds(@Param("userIds") Collection<String> userIds, @Param("status") UserStatus status);
}
