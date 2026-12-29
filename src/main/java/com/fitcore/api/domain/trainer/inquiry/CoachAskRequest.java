package com.fitcore.api.domain.trainer.inquiry;

import java.util.List;

import com.fitcore.api.domain.trainer.inquiry.CoachIntent.Subject;
import com.fitcore.api.domain.trainer.inquiry.CoachIntent.When;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 트레이너의 질문 하나. linkId 는 지금 화면에서 고른 연결이고, context 는 바로 앞 답의 주제와 기간뿐이다.
 *
 * <p>주제와 기간은 문자열로 받아 직접 확인한다. enum 으로 받으면 받은 값이 오류 메시지에 남을 수 있다. 둘 다 아는 값이어도
 * 답한 적이 없는 짝이면 거절한다. 하루(THIS_WEEK_MON 등)는 AGENDA 에만 있고, 회원 비교에는 NEXT_WEEK 가 없다.
 *
 * <p>history 는 앞 답들의 주제와 기간 0~3개이고 질문이나 답의 글은 담지 못한다. 없으면 빈 목록이다. 하나라도 모르는 값이면
 * 고쳐 읽거나 빼지 않고 전체를 거절한다. context 는 지금처럼 권한을 확인한 뒤 서비스가 확인한다.
 */
public record CoachAskRequest(String question, String linkId, Context context, List<Context> history) {
    static final int MAX_HISTORY = 3;

    public CoachAskRequest {
        history = history == null ? List.of() : known(history);
    }

    /** history 를 보내지 않는 이전 요청. */
    public CoachAskRequest(String question, String linkId, Context context) {
        this(question, linkId, context, List.of());
    }

    public record Context(String topic, String period) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    private static List<Context> known(List<Context> history) {
        if (history.size() > MAX_HISTORY) throw invalid();
        for (Context each : history) {
            if (each == null || !Subject.of(each.topic()).allows(When.of(each.period()))) throw invalid();
        }
        return List.copyOf(history);
    }

    /** 받은 값은 오류에 넣지 않는다. */
    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }

    /** Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 질문과 연결을 가린다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
