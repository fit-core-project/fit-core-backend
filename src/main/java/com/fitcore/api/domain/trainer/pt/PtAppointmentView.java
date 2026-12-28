package com.fitcore.api.domain.trainer.pt;

/**
 * API 응답이자 다른 모듈이 {@link PtAppointmentService#list} 로 받는 값.
 *
 * @param date      KST 날짜, yyyy-MM-dd
 * @param startTime KST 시각, HH:mm
 * @param endTime   KST 시각, HH:mm. 이 시각은 포함하지 않는다.
 * @param status    PENDING, CONFIRMED, DECLINED, CANCELLED 중 하나
 */
public record PtAppointmentView(
    String id, String linkId, String date, String startTime, String endTime, String status, long version
) {
    /** Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 가린다. */
    @Override
    public String toString() {
        return "[redacted]";
    }
}
