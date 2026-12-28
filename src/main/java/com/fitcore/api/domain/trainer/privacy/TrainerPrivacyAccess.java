package com.fitcore.api.domain.trainer.privacy;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

@Component
@RequiredArgsConstructor
class TrainerPrivacyAccess implements PrivacyAccess {
    private final TrainerAccess access;

    private final UserRepository users;

    @Override
    public void requireMember(String userId) {
        // Grant, suspension and withdrawal lock the same user before touching any consent row.
        users.findForUpdateByUserId(userId).orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_DENIED));
        access.requireMember(userId);
    }

    @Override public void requireAdmin(String userId) { access.requireAdmin(userId); }
    @Override public boolean activeMember(String userId) { return access.activeMember(userId); }
    @Override public long epoch(String userId) { return access.epoch(userId); }
}
