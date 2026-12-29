package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountViews.TrainerApplicationResponse;
import com.fitcore.api.domain.trainer.account.AccountViews.TrainerMe;

/**
 * 본인의 역할 조회. 트레이너는 소유자 관리자가 직접 지정하므로 새 신청은 받지 않는다.
 * 예전에 낸 신청은 본인이 확인하거나 취소할 수 있다. 심사 중으로 남아 있으면 이메일로 소셜 계정을 연결할 수 없다.
 */
@Service
@RequiredArgsConstructor
public class TrainerAccountService {
    private final AccountAccessStore accounts;
    private final TrainerApplicationStore applications;
    private final TrainerAccess trainerAccess;

    @Transactional(readOnly = true)
    public TrainerMe me(String userId) {
        AccountSnapshot account = accounts.find(userId).orElseThrow(AccountAccessException::denied);
        // ADMIN 은 소유자이거나 위임이 유효한 로그인에만 알린다. 아니면 관리자 API 가 모두 403 이다.
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        AccountRole role = trainerAccess.activeAdmin(authentication)
            ? AccountRole.ADMIN
            : account.role() == AccountRole.TRAINER ? AccountRole.TRAINER : AccountRole.MEMBER;
        TrainerApplicationStatus application = applications.findLatest(userId)
            .map(TrainerApplicationStore.Row::status)
            .orElse(TrainerApplicationStatus.NONE);
        return new TrainerMe(role, application, trainerAccess.activeOwner(authentication));
    }

    @Transactional(readOnly = true)
    public TrainerApplicationResponse mine(String userId) {
        return applications.findLatest(userId)
            .map(TrainerApplicationStore.Row::toResponse)
            .orElseThrow(AccountAccessException::applicationNotFound);
    }

    /** 심사 중인 신청만 지운다. 이미 없으면 그대로 성공한다. */
    @Transactional
    public void cancel(String userId) {
        accounts.lock(userId).orElseThrow(AccountAccessException::denied);
        applications.deletePending(userId);
    }
}
