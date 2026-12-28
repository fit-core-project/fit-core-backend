package com.fitcore.api.domain.workout.repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.fitcore.api.domain.workout.entity.WorkoutSessionEntity;

public interface WorkoutSessionRepository extends JpaRepository<WorkoutSessionEntity, String> {
    Optional<WorkoutSessionEntity> findByIdAndUserId(String id, String userId);

    Page<WorkoutSessionEntity> findByUserId(String userId, Pageable pageable);

    // Only dates with at least one recorded set. The caller supplies the authorized owner and calendar window.
    @Query("""
        select distinct s.workoutDate from WorkoutSessionEntity s join s.workoutSets ws
        where s.userId = :userId and s.workoutDate between :since and :through
          and ws.setIndex >= 1 and ws.reps > 0
        order by s.workoutDate
        """)
    List<LocalDate> findCompletedWorkoutDates(
        @Param("userId") String userId,
        @Param("since") LocalDate since,
        @Param("through") LocalDate through
    );
}
