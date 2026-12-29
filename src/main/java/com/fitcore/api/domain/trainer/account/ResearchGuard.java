package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;

/** 연구 기능이 요청마다 물어보는 문. 결과를 보관하지 말고 부를 때마다 다시 확인해야 취소가 바로 적용된다. */
@Component("researchGuard")
@RequiredArgsConstructor
public class ResearchGuard {
    private final DelegationAccess access;

    /**
     * 지금 요청한 본인이 userId 이고, 유효한 RESEARCHER 권한이 있으며, 이 로그인에서 8시간 안에 MFA 를 확인했는지.
     * 요청 밖(예약 작업, 다른 스레드)과 샌드박스에서는 false 다. 소유자도 이 권한을 받지 않았으면 false 다.
     */
    public boolean allowed(String userId) {
        return access.allowed(userId, GrantType.RESEARCHER);
    }
}
