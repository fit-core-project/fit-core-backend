package com.fitcore.api.domain.trainer.inquiry;

/**
 * 트레이너의 질문 하나. linkId 는 지금 화면에서 고른 연결이고, context 는 바로 앞 답의 주제와 기간뿐이다.
 *
 * <p>주제와 기간은 문자열로 받아 직접 확인한다. enum 으로 받으면 받은 값이 오류 메시지에 남을 수 있다. 둘 다 아는 값이어도
 * 답한 적이 없는 짝이면 거절한다. 하루(THIS_WEEK_MON 등)는 AGENDA 에만 있고, 회원 비교에는 NEXT_WEEK 가 없다.
 */
public record CoachAskRequest(String question, String linkId, Context context) {
    public record Context(String topic, String period) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    /** Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 질문과 연결을 가린다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
