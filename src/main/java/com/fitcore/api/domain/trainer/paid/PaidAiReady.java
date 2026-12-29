package com.fitcore.api.domain.trainer.paid;

import java.util.List;

/**
 * GET /api/v1/ai/readiness 응답. AI 서버가 보낸 글자를 그대로 옮기지 않고 아는 기능 이름만 담는다.
 *
 * @param paidReady     선불 AI 를 지금 쓸 수 있는 기능이 하나라도 있는지
 * @param readyFeatures 쓸 수 있는 기능. paidReady 가 false 면 비어 있다.
 */
public record PaidAiReady(boolean paidReady, List<PaidAiFeature> readyFeatures) {
    static final PaidAiReady NO = new PaidAiReady(false, List.of());

    boolean covers(PaidAiRoute route) {
        return paidReady && readyFeatures.contains(route.costFeature());
    }
}
