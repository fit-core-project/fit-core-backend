package com.fitcore.api.domain.trainer.membership;

public enum MembershipStatus {
    PENDING,
    ACTIVE,
    REJECTED,
    /** 회원이 취소했거나, 승인 전에 어느 한쪽의 역할·상태가 바뀌어 무효가 된 신청 */
    CANCELED,
    /** 연결 해제, 정지, 강등, 탈퇴로 끝난 승인. 다시 살아나지 않는다. */
    RELEASED;

    boolean open() {
        return this == PENDING || this == ACTIVE;
    }
}
