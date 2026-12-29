package com.fitcore.api.domain.trainer.desk;

import java.time.Instant;
import java.util.List;

import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.response.RoutineFinalResponse;
import com.fitcore.api.domain.trainer.pt.PtAppointmentView;

/**
 * 요청과 응답. 요청 값은 서비스가 직접 확인한다. Bean Validation 예외 메시지에는 거부된 값이 들어간다.
 * 정수는 JSON 정수만 받으려고 Object 로 둔다. 숫자 타입이면 "1" 이나 1.5 도 정수로 바뀌어 들어온다.
 *
 * <p>Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 toString 을 모두 가린다.
 */
final class DeskDtos {
    private static final String REDACTED = "[redacted]";

    private DeskDtos() {
    }

    // ---- 전체 보기 ----

    /**
     * @param lessons          요청한 기간의 대기와 확정. PT 가 꺼져 있으면 비어 있다.
     * @param pendingProposals 기간과 관계없이 아직 수락할 수 있는 제안. PT 가 꺼져 있으면 null
     * @param missingOutcomes  기간과 관계없이 끝났는데 결과가 없는 확정 수업. 수업 기록이 꺼져 있으면 null
     */
    record Overview(String today, String from, String to, boolean ptEnabled, boolean outcomesEnabled,
                    List<MemberView> members, List<LessonView> lessons, LessonGroup pendingProposals,
                    LessonGroup missingOutcomes) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /**
     * @param appliedOn     신청한 KST 날짜. 이름이 같은 회원을 구분할 때 쓴다.
     * @param ledgerVersion 수업 결과를 기록할 때 보낼 값. 수업 기록이 꺼져 있으면 null
     */
    record MemberView(String linkId, String name, String appliedOn, boolean sameName, Long ledgerVersion) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /**
     * @param expired 시작 시각이 지나 더는 수락할 수 없는 제안
     * @param outcome COMPLETED, NO_SHOW. 기록이 없거나 정정했으면 null
     */
    record LessonView(String id, String linkId, String date, String startTime, String endTime, String status,
                      long version, boolean expired, String outcome, String seriesId) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** @param count 전체 수. items 는 앞에서부터 정해진 수까지만 있다. */
    record LessonGroup(int count, List<LessonView> items) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    // ---- 반복 수업 ----

    record SeriesRequest(String requestId, String startDate, Object weeks, List<String> daysOfWeek, String startTime,
                         String endTime, List<String> skipDates) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record SeriesPreview(List<Occurrence> occurrences, int conflictCount) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** @param conflict OVERLAP, PAST. 예약할 수 있으면 null */
    record Occurrence(String date, String conflict) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record Series(String seriesId, String linkId, List<PtAppointmentView> lessons) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    // ---- 루틴 보내기 ----

    record SendRequest(String requestId, String routineFinalId) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    /** 수락, 거절, 회수. */
    record DecisionRequest(Object version) {
    }

    /** 트레이너가 보는 값. routineFinalId 는 트레이너의 원본이라 회원에게는 주지 않는다. */
    record DeliveryView(String id, String linkId, String routineFinalId, String status, long version, int exerciseCount,
                        int totalEstimatedTime, Instant sentAt, Instant decidedAt) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record DeliveryList(List<DeliveryView> deliveries) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record InboxItem(String id, String linkId, long version, Instant sentAt, int totalEstimatedTime,
                     List<RoutineBlock> routineBlocks) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record Inbox(List<InboxItem> deliveries) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record Accepted(String deliveryId, RoutineFinalResponse routine) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    // ---- 메모 ----

    record NoteRequest(String requestId, String body) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record NoteChange(Object version, String body) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record NoteView(String id, String body, long version, Instant createdAt, Instant updatedAt) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }

    record NoteList(List<NoteView> notes) {
        @Override
        public String toString() {
            return REDACTED;
        }
    }
}
