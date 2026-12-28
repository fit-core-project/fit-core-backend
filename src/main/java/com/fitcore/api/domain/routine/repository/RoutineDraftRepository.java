package com.fitcore.api.domain.routine.repository;

import java.util.Optional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.stereotype.Repository;

import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;

@Repository
public interface RoutineDraftRepository extends JpaRepository<RoutineDraftEntity, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RoutineDraftEntity> findForUpdateById(String id);
}
