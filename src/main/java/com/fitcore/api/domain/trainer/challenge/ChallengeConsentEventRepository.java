package com.fitcore.api.domain.trainer.challenge;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ChallengeConsentEventRepository extends JpaRepository<ChallengeConsentEvent, String> {
    List<ChallengeConsentEvent> findByUserId(String userId);
}
