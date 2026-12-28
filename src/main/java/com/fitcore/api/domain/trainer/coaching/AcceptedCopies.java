package com.fitcore.api.domain.trainer.coaching;

import java.util.List;

/**
 * 연결별로 회원이 초대를 수락해 받은 루틴 복제본 목록. 초대·연결(V15) 담당이 빈으로 구현한다.
 *
 * <p>구현이 없으면 일정 제안은 열리지 않는다. 회원 소유의 다른 루틴으로 범위를 넓히지 않기 위해서다.
 */
public interface AcceptedCopies {

    /**
     * @param routineFinalId       회원 소유 복제본
     * @param sourceRoutineFinalId 트레이너 원본. 모르면 null
     */
    record Copy(String routineFinalId, String sourceRoutineFinalId) {
        @Override
        public String toString() {
            return "Copy[redacted]";
        }
    }

    /** 수락이 끝난 복제본을 수락 순서로 돌려준다. 없으면 빈 목록. */
    List<Copy> forLink(String linkId);
}
