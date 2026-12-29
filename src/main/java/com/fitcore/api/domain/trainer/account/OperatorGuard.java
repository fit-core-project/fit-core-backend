package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;

/** 운영자에게 열어 줄 기능이 요청마다 물어보는 문. 기존 관리자 기능은 이 문을 쓰지 않으므로 운영자에게 닫혀 있다. */
@Component("operatorGuard")
@RequiredArgsConstructor
public class OperatorGuard {
    private final DelegationAccess access;

    /** ResearchGuard.allowed 와 같은 조건을 OPERATOR 권한으로 확인한다. */
    public boolean allowed(String userId) {
        return access.allowed(userId, GrantType.OPERATOR);
    }
}
