package com.fitcore.api.domain.trainer.paid;

/**
 * 계정 하나가 KST 하루에 쓸 수 있는 기능별 요청 수. 역할이나 설정으로 늘릴 수 없고 확인된 소유자와 그 소유자가 고른 합성
 * 계정에게만 적용하지 않는다. 선언 순서가 응답 순서다.
 */
public enum PaidAiFeature {
    ROUTINE(5),
    DIET(10),
    WORKOUT(15),
    SUPPLEMENT(10),
    /** 이미지 입력은 아직 받지 않는다. 이 한도를 쓰는 경로가 없다. */
    IMAGE(3);

    private final int perDay;

    PaidAiFeature(int perDay) {
        this.perDay = perDay;
    }

    public int perDay() {
        return perDay;
    }
}
