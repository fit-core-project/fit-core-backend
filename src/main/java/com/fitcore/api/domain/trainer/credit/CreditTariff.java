package com.fitcore.api.domain.trainer.credit;

/** 외부 모델 호출 한 번의 크레딧. 값을 바꾸면 VERSION 도 올려 이미 쓴 호출과 구분한다. */
public final class CreditTariff {
    static final int VERSION = 1;
    /** 가장 싼 호출. 잔액이 이보다 적으면 아무것도 부를 수 없다. */
    public static final int CHEAPEST = 1;

    private CreditTariff() {
    }

    /** @param feature 금액을 예약하는 기능의 이름. 값을 정하지 않은 기능은 무료가 아니라 오류다. */
    public static int price(String feature) {
        return switch (feature) {
            case "WORKOUT" -> 1;
            case "SUPPLEMENT" -> 2;
            case "DIET" -> 20;
            case "ROUTINE" -> 30;
            default -> throw new IllegalArgumentException("No credit price for this feature");
        };
    }
}
