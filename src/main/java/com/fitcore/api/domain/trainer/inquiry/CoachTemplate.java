package com.fitcore.api.domain.trainer.inquiry;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import com.fitcore.api.domain.trainer.inquiry.CoachAskResponse.Part;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Topic;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 권한 확인을 마친 도구의 답 1~3개를 응답 하나로 만든다. 답, 출처, 행은 받은 그대로 쓰고 새 문장이나 숫자를 만들지 않는다.
 *
 * <p>재료는 검증된 도구 출력뿐이다. 모델은 허용된 형식을 선택할 수만 있다.
 */
final class CoachTemplate {
    static final int MAX_PARTS = 3;
    private CoachTemplate() {
    }

    /**
     * 답이 하나면 안내, 조회, 되묻기 모두 받은 응답 그대로다. 둘 이상이면 AI 이고, 다음 질문의 context 가 될 topic 과 period 는
     * 마지막 답의 것이다.
     *
     * @throws IllegalArgumentException 1~3개가 아니거나, 둘 이상인데 조회가 아닌 답이나 주제와 기간이 같은 답이 섞였을 때
     */
    static CoachAskResponse compose(String template, List<CoachAskResponse> parts) {
        if (parts == null || parts.isEmpty() || parts.size() > MAX_PARTS || parts.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("one to three parts are required");
        }
        if (parts.size() == 1) return parts.getFirst();

        var asked = new HashSet<List<String>>();
        for (CoachAskResponse part : parts) {
            if (!measured(part) || !asked.add(List.of(part.topic(), part.period()))) {
                throw new IllegalArgumentException("parts must be distinct tool answers");
            }
        }
        CoachAskResponse last = parts.getLast();
        return new CoachAskResponse(join(template, parts.stream().map(CoachAskResponse::answer).toList()),
            last.topic(), last.period(), "AI",
            parts.stream().flatMap(part -> part.sources().stream()).distinct().toList(),
            parts.stream().flatMap(part -> part.rows().stream()).toList(), last.suggestions(),
            parts.stream().map(part -> new Part(part.answer(), part.topic(), part.period(), part.mode(),
                part.sources(), part.rows(), part.suggestions()))
                .toList());
    }

    /** 도구가 조회한 답인지. 안내와 되묻기, 이미 합친 답은 다른 답과 합치지 않는다. */
    private static boolean measured(CoachAskResponse part) {
        if (!"LOCAL".equals(part.mode()) && !"AI".equals(part.mode()) || !part.parts().isEmpty()) return false;
        try {
            Subject subject = Subject.of(part.topic());
            return subject != Topic.GUIDE && subject != Topic.UNKNOWN && subject.allows(When.of(part.period()));
        } catch (BusinessException unknown) {
            return false;
        }
    }

    private static String join(String template, List<String> answers) {
        String body = String.join("\n\n", answers);
        if (template == null) return body;
        return switch (template) {
            case "COMPARE" -> "비교할 기록\n" + body;
            case "SUMMARY" -> "조회 요약\n" + body;
            case "STEPS" -> answers.stream().map(answer -> "• " + answer).collect(Collectors.joining("\n\n"));
            default -> body;
        };
    }
}
