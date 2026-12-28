package com.fitcore.api.domain.trainer.challenge;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ChallengeReportRepository extends JpaRepository<ChallengeReport, String> {
    List<ChallengeReport> findByParticipationIdIn(Collection<String> participationIds);

    Optional<ChallengeReport> findByParticipationIdAndReporterUserId(String participationId, String reporterUserId);
}
