package com.fitcore.api.domain.trainer.pt;

/**
 * 요청 본문. 값은 서비스가 직접 확인한다. Bean Validation 예외 메시지에는 거부된 값이 들어간다.
 * version 은 JSON 정수만 받으려고 Object 로 둔다. 숫자 타입이면 "1" 이나 1.5 도 정수로 바뀌어 들어온다.
 */
public final class PtAppointmentRequests {
    private static final String REDACTED = "[redacted]";

    private PtAppointmentRequests() {
    }

    public record CreateRequest(String date, String startTime, String endTime) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    public record RescheduleRequest(Object version, String date, String startTime, String endTime) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 수락, 거절, 취소. */
    public record DecisionRequest(Object version) {
    }
}
