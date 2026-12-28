package com.fitcore.api.domain.trainer.membership;

public record MembershipApplyRequest(String code) {

    /** 코드가 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "MembershipApplyRequest[code=***]";
    }
}
