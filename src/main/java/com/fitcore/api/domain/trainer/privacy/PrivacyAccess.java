package com.fitcore.api.domain.trainer.privacy;

/**
 * V14 account.TrainerAccess 를 연결하는 포트. 구현 빈이 없으면 모든 권한을 거부한다(PrivacyAccessGate).
 * 어댑터 코드는 privacy-wiring.md 2-1에 있다.
 */
public interface PrivacyAccess {

    /** 활성 회원이 아니면 예외. */
    void requireMember(String userId);

    /** 검증된 관리자가 아니면 예외. JWT 의 ROLE_ADMIN 만으로 통과시키면 안 된다. */
    void requireAdmin(String userId);

    boolean activeMember(String userId);

    /** 역할·정지 상태가 바뀔 때마다 커지는 값. */
    long epoch(String userId);
}
