package com.fitcore.api.domain.user.repository;

import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import com.fitcore.api.domain.user.entity.UserProfileEntity;

public interface UserRepository extends JpaRepository<UserProfileEntity, String> {
    // 계정 통합의 기준이 되는 이메일 조회
    Optional<UserProfileEntity> findByEmail(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<UserProfileEntity> findForUpdateByUserId(String userId);

    boolean existsByNickname(String nickname);
}
