package com.fitcore.api.domain.trainer.inquiry;

import java.time.LocalDate;
import java.util.List;

/**
 * PT 캘린더(V24)를 읽는 유일한 통로. 구현은 PtAppointmentService.list 를 감싸는 어댑터로 통합 때 추가한다.
 * 구현이 없거나 둘 이상이면 PT 질문은 계산 불가로 답한다. V19 루틴 일정으로 대신하면 안 된다.
 *
 * <p>구현은 로그인한 트레이너의 권한과 연결을 호출할 때마다 다시 확인하고, 볼 수 없으면 예외를 던져야 한다.
 * 빈 목록은 "이 기간에 예약이 없다"는 뜻이므로 실패나 일부 결과를 빈 목록으로 돌려주면 안 된다.
 */
public interface PtScheduleReader {

    enum Status { PENDING, CONFIRMED, DECLINED, CANCELLED }

    /** 예약 한 건의 요약. 날짜는 KST. */
    record PtSummary(String linkId, LocalDate date, Status status) {
    }

    /** from 과 to 를 모두 포함하는 기간의 모든 예약. */
    List<PtSummary> list(String linkId, LocalDate from, LocalDate to);
}
