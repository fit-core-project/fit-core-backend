package com.fitcore.api.domain.trainer.care;

import java.util.Map;
import java.util.Set;

/**
 * 한 번의 조회에서 이미 확인한 범위. 이 안의 연결만 읽는다.
 *
 * @param ownerEpoch 샌드박스 소유자의 권한 세대. 실제 트레이너면 null
 * @param parties    연결 ID 별 회원
 */
record CareScope(String trainerId, long trainerEpoch, Long ownerEpoch, Map<String, Party> parties) {

    /** epoch 는 연결을 만들 때의 값이고, 유효한 연결이면 회원의 지금 권한 세대와 같다. */
    record Party(String memberId, long epoch) {
    }

    Set<String> linkIds() {
        return parties.keySet();
    }

    /**
     * 연결 ID 로 찾은 행의 회원이 그 연결의 회원인지. 두 값이 같다는 것은 DB 제약이 지켜 주지 않는다. 콜레이션이 다를 수 있어 SQL 로
     * 조인하지 않고 여기서 비교한다.
     */
    boolean owns(String linkId, String memberId) {
        Party party = parties.get(linkId);
        return party != null && party.memberId().equals(memberId);
    }
}
