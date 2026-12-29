package com.fitcore.api.domain.trainer.sessions;

import java.util.List;

import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.AppointmentView;

/** 정산 응답. 요청은 {@link PtSessionDtos.OutcomeRequest} 를 그대로 쓴다. 디버그 로그에 남지 않게 toString 을 모두 가린다. */
public final class PtSettlementDtos {
    private static final String REDACTED = "[redacted]";

    private PtSettlementDtos() {
    }

    /**
     * 멈춘 연결 하나. state 는 PAUSED 또는 ENDED 다. linkedAt(연결한 시각)과 stoppedAt 은 같은 형식의 KST 다. registered 와
     * remaining 은 유효한 등록이 없으면 null 로, 0(소진)과 다르다.
     */
    public record Settlement(
        String linkId, String applicationId, String state, String linkedAt, String stoppedAt,
        long version, Long registered, long completed, long deducted, Long remaining,
        List<AppointmentView> unprocessed, int unprocessedCount
    ) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record Settlements(List<Settlement> items, boolean hasNext) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** outcome 은 COMPLETED, NO_SHOW, 또는 결과가 없으면 null. */
    public record PastLesson(AppointmentView lesson, String outcome) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record PastLessons(List<PastLesson> items, boolean hasNext) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }
}
