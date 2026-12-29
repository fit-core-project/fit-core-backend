package com.fitcore.api.domain.trainer.cost;

import java.time.Instant;

/**
 * 확인된 무료 지급 한 번, 또는 소유자가 승인한 선불 사용 한 번. external 은 이 원장 밖에서 이미 썼거나 아직 정산되지 않은
 * 금액이다.
 */
record BudgetCycle(String id, Instant startsAt, Instant expiresAt, long grant, long external, long qaHeld,
                   long reserve, long memberLimit, long trainerLimit) {

    static final String PREPAID_ID = "fitcore-prepaid-20261229";
    /**
     * 실제로 쓸 수 있는 상한. 승인 당시 확인된 잔액 55.10 의 80% 다. 설정에는 이미 줄인 금액을 적고 코드는 비율을 다시 곱하지
     * 않는다. 더 충전해도 이 값을 넘겨 쓸 수 없다.
     */
    static final long MAX_PREPAID = BudgetMoney.cents("44.08");

    /**
     * 선불 모드의 유일한 주기. 이름과 기간은 고정이고 달이나 해가 바뀌어도 새로 시작하지 않는다. grant 는 회원·트레이너·모든
     * 경로가 함께 쓰는 누적 상한이며, 트레이너 몫이나 개발·평가 몫을 따로 떼지 않는다.
     *
     * <p>V22 는 두 풀 상한의 합이 grant 를 넘는 행을 받지 않으므로 전액을 MEMBER 칸에 적는다. 선불의 예약 판단은 풀 상한을
     * 보지 않으니({@link AiBudgetConfig#check}) TRAINER 칸의 0 은 저장 형식일 뿐이다.
     */
    static BudgetCycle prepaid(long available) {
        if (available <= 0 || available > MAX_PREPAID) {
            throw new IllegalArgumentException("prepaid amount");
        }
        return new BudgetCycle(PREPAID_ID, Instant.parse("2026-12-29T00:00:00Z"),
            Instant.parse("2027-01-12T15:00:00Z"), available, 0, 0, 0, available, 0);
    }

    long limit(BudgetPool pool) {
        return switch (pool) {
            case MEMBER -> memberLimit;
            case TRAINER -> trainerLimit;
        };
    }

    /** external 을 뺀 모든 조건이 같은지. */
    boolean sameTerms(BudgetCycle other) {
        return withExternal(0).equals(other.withExternal(0));
    }

    BudgetCycle withExternal(long amount) {
        return new BudgetCycle(id, startsAt, expiresAt, grant, amount, qaHeld, reserve, memberLimit, trainerLimit);
    }
}
