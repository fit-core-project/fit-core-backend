package com.fitcore.api.domain.trainer.paid;

import java.util.List;

/**
 * GET /api/trainer/ai-budget/me 응답. 요청 수만 담고 금액은 담지 않는다.
 *
 * @param approved    항상 true. 활성 계정이면 트레이너 승인 없이 쓸 수 있다. 기존 화면이 읽는 필드라 남겨 둔다.
 * @param enabled    서버 설정이 모두 갖춰져 외부 모델 호출이 열려 있는지. 남은 금액까지 뜻하지는 않는다.
 * @param dayKst      yyyy-MM-dd
 * @param limits     이번 요청이 쓰는 계정의 횟수. 샌드박스에서는 고른 합성 계정의 것이다.
 * @param blockReason AI 전체가 막힌 이유(PaidAiException 의 코드). 막히지 않았으면 null
 * @param unlimited  하루 총량과 기능별 한도를 적용하지 않는지. MASTER, SANDBOX_TRAINER, SANDBOX_MEMBER 만 true 다. 전체
 *                   한도와 금액은 그대로 적용된다.
 * @param quotaScope 누구의 한도인지
 */
public record PaidAiUsage(boolean approved, boolean enabled, String dayKst, List<Limit> limits, String blockReason,
                          boolean unlimited, QuotaScope quotaScope) {

    /** 이름이 그대로 응답 값이다. */
    public enum QuotaScope {
        /** 확인된 소유자 본인 */
        MASTER,
        /** 지금 확인된 소유자가 고른 합성 트레이너. 횟수는 그 합성 트레이너의 것으로 센다. */
        SANDBOX_TRAINER,
        /** 지금 확인된 소유자가 고른 합성 회원. 횟수는 열 명이 저마다 따로 센다. */
        SANDBOX_MEMBER,
        /** 처리하는 사이 초기화된 것처럼 고른 합성 계정을 다시 확인하지 못한 요청. 그 계정의 횟수에 보통 한도를 적용한다. */
        SANDBOX,
        /** 위임받은 관리자를 포함한 나머지 모두 */
        ACCOUNT;

        /** 본인의 한도를 적용하지 않고 세기만 하는지 */
        boolean unlimited() {
            return this == MASTER || this == SANDBOX_TRAINER || this == SANDBOX_MEMBER;
        }
    }

    /**
     * @param limit     보통 계정의 한도. unlimited 면 참고 값이다.
     * @param used      실제로 쓴 횟수. unlimited 면 limit 보다 클 수 있다.
     * @param remaining unlimited 면 늘 limit 과 같다. unlimited 를 모르는 화면이 0 을 보고 막지 않게 한다.
     */
    public record Limit(PaidAiFeature feature, int limit, int used, int remaining) {
    }
}
