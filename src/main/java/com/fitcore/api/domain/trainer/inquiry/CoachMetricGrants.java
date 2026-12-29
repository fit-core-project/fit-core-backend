package com.fitcore.api.domain.trainer.inquiry;

/**
 * 회원이 연결 하나에 따로 켠 코치 도우미 공유. 항목별 기록 공유(V16)와 별개이고, 켠 적이 없으면 꺼져 있다.
 *
 * <p>bodyTrend 는 오늘을 포함한 최근 90일의 측정일·체중·골격근량·체지방률 요약과 전체 변화, nutritionTargets 는 오늘의 하루 목표
 * 칼로리와 단백질까지만 허락한다. 사진, 상세 항목, 메모는 어느 쪽에도 들어 있지 않다.
 */
public interface CoachMetricGrants {

    /** revision 은 회원이 저장할 때마다 바뀐다. 둘 다 꺼져 있으면 빈 문자열이다. */
    record Grant(boolean bodyTrend, boolean nutritionTargets, String revision) {
    }

    /**
     * 부를 때마다 DB 에서 다시 확인한다. 권한이 없거나 확인하지 못하면 예외 없이 {@code Grant(false, false, "")} 다.
     * 자료를 읽기 전과 답하기 직전에 부르고, 두 결과가 다르면 읽은 값을 쓰지 않는다.
     */
    Grant lookup(String trainerId, String linkId);
}
