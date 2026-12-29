package com.fitcore.api.domain.trainer.paid;

import java.util.List;

/**
 * GET /api/trainer/ai-budget/me 응답. 요청 수만 담고 금액은 담지 않는다.
 *
 * @param approved    항상 true. 활성 계정이면 트레이너 승인 없이 쓸 수 있다. 기존 화면이 읽는 필드라 남겨 둔다.
 * @param enabled    서버 설정이 모두 갖춰져 외부 모델 호출이 열려 있는지. 남은 금액까지 뜻하지는 않는다.
 * @param dayKst      yyyy-MM-dd
 * @param blockReason AI 전체가 막힌 이유(PaidAiException 의 코드). 막히지 않았으면 null
 */
public record PaidAiUsage(boolean approved, boolean enabled, String dayKst, List<Limit> limits, String blockReason) {

    public record Limit(PaidAiFeature feature, int limit, int used, int remaining) {
    }
}
