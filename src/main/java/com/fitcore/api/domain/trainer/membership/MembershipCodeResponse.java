package com.fitcore.api.domain.trainer.membership;

import java.time.Instant;

/** 원문 코드는 이 응답에서만 볼 수 있다. */
public record MembershipCodeResponse(String code, Instant expiresAt) {

    /** 코드가 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "MembershipCodeResponse[code=***, expiresAt=" + expiresAt + "]";
    }
}
