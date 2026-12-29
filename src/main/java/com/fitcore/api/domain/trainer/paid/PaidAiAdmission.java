package com.fitcore.api.domain.trainer.paid;

/**
 * 외부 모델 호출 한 번을 누가 내는지. 돈을 예약하기 전의 판단이며, 잔액이 충분한지는 예약할 때 다시 확인한다.
 *
 * @param requestId 금액 예약의 requestId. 같은 Idempotency-Key 로 다시 온 요청이면 같은 값이다.
 * @param exempt    크레딧을 쓰지 않는 호출인지. 확인된 소유자와 그 샌드박스만 true
 * @param trainerId 크레딧을 내는 트레이너. exempt 일 때만 null
 */
public record PaidAiAdmission(String requestId, boolean exempt, String trainerId) {

    /** 낼 사람을 모르는 호출이 조용히 무료가 되지 않게 한다. */
    public PaidAiAdmission {
        if (exempt != (trainerId == null)) {
            throw new IllegalArgumentException("A call is either exempt or paid by a trainer");
        }
    }

    public static PaidAiAdmission creditFree(String requestId) {
        return new PaidAiAdmission(requestId, true, null);
    }
}
