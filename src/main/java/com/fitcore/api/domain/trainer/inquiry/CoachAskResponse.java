package com.fitcore.api.domain.trainer.inquiry;

import java.util.List;

/**
 * 질문 하나의 답. mode 는 LOCAL, AI, GUIDE, CLARIFY 중 하나이고 AI 는 모델이 고른 주제를 확인해 답했을 때만이다.
 *
 * <p>topic 과 period 를 다음 질문의 context 로 그대로 쓸 수 있다. CLARIFY 의 topic 은 늘 UNKNOWN 이라 이어지지 않는다.
 */
public record CoachAskResponse(
    String answer,
    String topic,
    String period,
    String mode,
    List<CoachToolResult.Source> sources,
    List<CoachToolResult.Row> rows,
    List<String> suggestions) {

    /** 회원 기록이 섞인 답이 DEBUG 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
