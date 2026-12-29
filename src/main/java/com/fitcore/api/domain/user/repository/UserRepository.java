package com.fitcore.api.domain.user.repository;

import java.util.Optional;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;

public interface UserRepository extends JpaRepository<UserProfileEntity, String> {
    // 계정 통합의 기준이 되는 이메일 조회
    Optional<UserProfileEntity> findByEmail(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<UserProfileEntity> findForUpdateByUserId(String userId);

    Optional<UserProfileEntity> findBySandboxOwnerIdAndSandboxPersona(String sandboxOwnerId, SandboxPersona sandboxPersona);

    /** 샌드박스의 합성 계정은 실제 회원의 닉네임을 막지 않는다. */
    @Query("""
        select count(u) > 0 from UserProfileEntity u
        where u.userId <> :userId and u.sandboxOwnerId is null and lower(trim(u.nickname)) = lower(:nickname)
        """)
    boolean nicknameTakenByOther(@Param("userId") String userId, @Param("nickname") String nickname);
}
