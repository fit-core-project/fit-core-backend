package com.fitcore.api.domain.trainer.privacy;

import java.util.OptionalLong;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

import lombok.RequiredArgsConstructor;

/** PrivacyAccess 구현이 없거나 하나로 정해지지 않으면 거부한다. */
@Component
@RequiredArgsConstructor
class PrivacyAccessGate {

    private final ObjectProvider<PrivacyAccess> provider;

    void requireMember(String userId) {
        required().requireMember(userId);
    }

    void requireAdmin(String userId) {
        required().requireAdmin(userId);
    }

    long epoch(String userId) {
        return required().epoch(userId);
    }

    /** 활성 회원이면 현재 epoch, 아니면 빈 값. */
    OptionalLong activeMemberEpoch(String userId) {
        PrivacyAccess access = provider.getIfUnique();
        if (access == null) {
            return OptionalLong.empty();
        }
        // epoch 를 먼저 읽는다. 그 사이 정지되면 activeMember 가 false 가 되어 거부된다.
        long epoch = access.epoch(userId);
        return access.activeMember(userId) ? OptionalLong.of(epoch) : OptionalLong.empty();
    }

    private PrivacyAccess required() {
        PrivacyAccess access = provider.getIfUnique();
        if (access == null) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return access;
    }
}
