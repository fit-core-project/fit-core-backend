package com.fitcore.api.domain.trainer.membership;

import java.time.Instant;

/** 신청 한 건. 상대의 사용자 ID 는 담지 않는다. linkId 는 ACTIVE 일 때만 있다. */
public record Membership(
    String applicationId, MembershipStatus status, String partnerAlias, String linkId, Instant createdAt) {

    /** 별칭이 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "Membership[" + applicationId + ", " + status + "]";
    }
}
