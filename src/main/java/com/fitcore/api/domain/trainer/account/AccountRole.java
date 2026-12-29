package com.fitcore.api.domain.trainer.account;

/**
 * 트레이너 기능의 역할. 한 계정은 하나만 가진다.
 * 기존 UserRole(ROLE_USER/ROLE_MANAGER/ROLE_ADMIN)과 별개이며 서로 변환하지 않는다.
 */
public enum AccountRole {
    MEMBER,  // 기본값
    TRAINER, // 소유자의 지정으로만
    ADMIN    // 설정된 소유자 본인이거나 소유자의 지정으로만. 이 값만으로는 권한이 없다(TrainerAccess)
}
