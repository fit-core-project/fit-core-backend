package com.fitcore.api.domain.trainer.account;

import com.fitcore.api.domain.user.enums.UserStatus;

record AccountSnapshot(String userId, AccountRole role, UserStatus status, long epoch, long minTokenEpoch) {

    boolean active() {
        return status == UserStatus.ACTIVE;
    }

    TrainerStatus trainerStatus() {
        if (role != AccountRole.TRAINER) {
            return null;
        }
        return active() ? TrainerStatus.APPROVED : TrainerStatus.SUSPENDED;
    }

    /** 관리 이력에 남기는 상태 표기. */
    String state() {
        return role + "/" + status;
    }
}
