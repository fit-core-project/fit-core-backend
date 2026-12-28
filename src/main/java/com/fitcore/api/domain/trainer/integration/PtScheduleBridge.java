package com.fitcore.api.domain.trainer.integration;

import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.inquiry.PtScheduleReader;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;

/**
 * 도우미의 PT 질문을 V24 의 권한 있는 조회에 잇는다. 로그인한 당사자, 활성 연결, 동의는 PtAppointmentService.list 가 부를
 * 때마다 확인하고, 볼 수 없으면 예외를 그대로 던진다. 빈 목록으로 바꾸면 "예약 없음"이라는 답이 된다.
 *
 * <p>list 는 회원 본인에게도 열리므로 트레이너인지는 CoachInquiryService 가 확인한다.
 * <br>PtAppointmentService 와 같은 플래그를 포함하므로 그 빈은 항상 함께 있다. PT 가 꺼지면 이 빈도 없어 계산 불가로 답한다.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
    name = {"fit.trainer.enabled", "fit.trainer.pt.enabled", "fit.trainer.help.enabled"}, havingValue = "true")
class PtScheduleBridge implements PtScheduleReader {
    private final PtAppointmentService appointments;

    @Override
    public List<PtSummary> list(String linkId, LocalDate from, LocalDate to) {
        return appointments.list(linkId, from, to).stream()
            .map(view -> new PtSummary(view.linkId(), LocalDate.parse(view.date()), Status.valueOf(view.status())))
            .toList();
    }
}
