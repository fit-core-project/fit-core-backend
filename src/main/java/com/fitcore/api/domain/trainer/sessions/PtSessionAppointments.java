package com.fitcore.api.domain.trainer.sessions;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * V24 예약을 읽고 잠그는 포트. 운영 구현은 아직 없으며 V24 와 합칠 때 어댑터를 추가한다. 구현 빈이 없거나 둘 이상이면
 * PT 횟수 API 는 읽기와 쓰기 모두 503 이고 아무것도 기록하지 않는다.
 *
 * <p>부르기 전에 {@link PtSessionGate} 가 역할, 활성 연결, 동의를 확인하고, 쓰기라면 양쪽 계정과 연결 행을 이미 잠갔다.
 * 종료 여부, 확정 상태, 소속 연결, 예약 버전은 {@link PtSessionService} 가 잠근 값으로 판단한다. 구현은 다음만 지킨다.
 * <ul>
 *   <li>부르는 쪽 트랜잭션에 참여한다. 새 트랜잭션을 열면 잠금이 바로 풀린다.
 *   <li>계정이나 연결을 다시 잠그지 않는다. 계정은 공유 잠금이라 배타로 올리면 InnoDB 에서 교착될 수 있다.
 * </ul>
 *
 * <p>V24 의 예약 변경도 다음을 지켜야 기록한 수업의 근거가 나중에 바뀌지 않는다.
 * <ul>
 *   <li>계정(ID 순), 연결, 예약 순서로 잠근다. 연결 행을 기다릴 때 계정을 배타로 쥐고 있으면 연결 해제와 InnoDB 에서
 *       교착된다 ({@link PtSessionGate} 의 holdAccount 참고).
 *   <li>이미 끝난 예약의 취소와 변경을 거절한다. 끝났는지는 잠금을 모두 얻은 뒤에 읽은 시각으로 판단하며, 종료 시각과 같으면
 *       끝난 것이다. 기다리기 전의 시각을 쓰면 방금 완료로 기록된 수업을 옮길 수 있다.
 * </ul>
 */
public interface PtSessionAppointments {
    ZoneId KST = ZoneId.of("Asia/Seoul");

    enum Status { PENDING, CONFIRMED, DECLINED, CANCELLED }

    /** 날짜와 시각은 KST. */
    record Appointment(String id, String linkId, LocalDate date, LocalTime startTime, LocalTime endTime,
                       Status status, long version) {
        Instant startsAt() {
            return date.atTime(startTime).atZone(KST).toInstant();
        }

        Instant endsAt() {
            return date.atTime(endTime).atZone(KST).toInstant();
        }
    }

    /** 이 연결의 PENDING 과 CONFIRMED 전부. 지난 예약도 기간 제한 없이 포함한다. 순서는 상관없다. */
    List<Appointment> reserved(String linkId);

    /** 이 연결의 예약 한 건을 커밋까지 배타 잠금하고, 잠금을 얻은 뒤의 값을 돌려준다. 상태는 거르지 않는다. */
    Optional<Appointment> lock(String linkId, String appointmentId);
}
