package com.fitcore.api.domain.trainer.membership;

/**
 * 트레이너의 정원.
 *
 * @param maxMembers 관리자가 정한 최대 활성 회원 수. 미설정이면 null 이고 새 승인을 할 수 없다.
 * @param activeCount 지금 승인·연결이 모두 유효한 고유 회원 수
 * @param remaining 더 승인할 수 있는 수. 미설정이면 0
 */
public record Capacity(Integer maxMembers, int activeCount, int remaining) {

    static Capacity of(Integer maxMembers, int activeCount) {
        return new Capacity(maxMembers, activeCount, maxMembers == null ? 0 : Math.max(0, maxMembers - activeCount));
    }
}
