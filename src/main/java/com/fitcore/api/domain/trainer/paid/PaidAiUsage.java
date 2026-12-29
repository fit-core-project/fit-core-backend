package com.fitcore.api.domain.trainer.paid;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * GET /api/trainer/ai-budget/me 응답. 요청 수만 담고 금액은 담지 않는다.
 *
 * @param approved    크레딧을 낼 트레이너가 정해졌거나 크레딧을 쓰지 않는 요청인지. 잔액이 남았다는 뜻은 아니다.
 * @param enabled    서버 설정이 모두 갖춰져 외부 모델 호출이 열려 있는지. 남은 금액까지 뜻하지는 않는다.
 * @param dayKst      yyyy-MM-dd
 * @param limits     이번 요청이 쓰는 계정의 횟수. 샌드박스에서는 고른 합성 계정의 것이다. 회원과 위임받은 관리자에게는 숫자를
 *                   보여 주지 않으므로 늘 비어 있다.
 * @param blockReason AI 전체가 막힌 이유(PaidAiException 의 코드). 막히지 않았으면 null
 * @param unlimited  하루 총량, 기능별 한도, 크레딧을 적용하지 않는지. MASTER, SANDBOX_TRAINER, SANDBOX_MEMBER 만 true 다.
 *                   전체 한도와 금액은 그대로 적용된다.
 * @param quotaScope 누구의 한도인지
 * @param sharedAvailableCredits 실제 트레이너 본인이 연결된 회원과 함께 지금 쓸 수 있는 크레딧. 0 이상의 정수이고 금액이 아니다.
 *                   소유자, 관리자, 회원, 합성 계정이면 null 이고 응답에 필드 자체가 없다.
 */
public record PaidAiUsage(boolean approved, boolean enabled, String dayKst, List<Limit> limits, String blockReason,
                          boolean unlimited, QuotaScope quotaScope,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Long sharedAvailableCredits) {

    /** 크레딧 잔액을 보여 주지 않는 응답 */
    public PaidAiUsage(boolean approved, boolean enabled, String dayKst, List<Limit> limits, String blockReason,
                       boolean unlimited, QuotaScope quotaScope) {
        this(approved, enabled, dayKst, limits, blockReason, unlimited, quotaScope, null);
    }

    /** 이름이 그대로 응답 값이다. */
    public enum QuotaScope {
        /** 확인된 소유자 본인 */
        MASTER,
        /** 지금 확인된 소유자가 고른 합성 트레이너. 횟수는 그 합성 트레이너의 것으로 센다. */
        SANDBOX_TRAINER,
        /** 지금 확인된 소유자가 고른 합성 회원. 횟수는 열 명이 저마다 따로 센다. */
        SANDBOX_MEMBER,
        /**
         * 처리하는 사이 초기화된 것처럼 고른 합성 계정을 다시 확인하지 못한 요청. 그 계정의 횟수에 보통 한도를 적용한다. 보낸
         * 사람이 여전히 소유자일 때만 끝낼 수 있으므로 크레딧은 쓰지 않는다.
         */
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
