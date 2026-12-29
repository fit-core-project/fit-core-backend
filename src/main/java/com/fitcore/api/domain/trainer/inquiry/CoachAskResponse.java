package com.fitcore.api.domain.trainer.inquiry;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 질문 하나의 답. mode 는 LOCAL, AI, GUIDE, CLARIFY 중 하나이고 AI 는 모델이 고른 주제를 확인해 답했을 때만이다.
 *
 * <p>topic 과 period 를 다음 질문의 context 로 그대로 쓸 수 있다. CLARIFY 의 topic 은 늘 UNKNOWN 이라 이어지지 않는다.
 *
 * <p>parts 는 여러 조회를 합친 답에만 있다. 비어 있으면 JSON 에 넣지 않아 답이 하나일 때의 모양은 이전과 같다.
 */
public record CoachAskResponse(
    String answer,
    String topic,
    String period,
    String mode,
    List<CoachToolResult.Source> sources,
    List<CoachToolResult.Row> rows,
    List<String> suggestions,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Part> parts) {

    public CoachAskResponse {
        parts = parts == null ? List.of() : List.copyOf(parts);
    }

    /** 조회 하나로 답한 응답. */
    public CoachAskResponse(String answer, String topic, String period, String mode, List<CoachToolResult.Source> sources,
                            List<CoachToolResult.Row> rows, List<String> suggestions) {
        this(answer, topic, period, mode, sources, rows, suggestions, List.of());
    }

    /** 합친 답 가운데 조회 하나의 몫. 응답을 다시 담지 않으므로 더 깊어지지 않는다. */
    public record Part(String answer, String topic, String period, String mode, List<CoachToolResult.Source> sources,
                       List<CoachToolResult.Row> rows, List<String> suggestions) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    /** 회원 기록이 섞인 답이 DEBUG 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
