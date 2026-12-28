package com.fitcore.api.domain.trainer.sessions;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 한 연결의 사건 전체에서 계산한 현재 상태. 정정된 사건은 정정 사건과 서로 상쇄되므로 둘 다 빼고 센다. */
final class PtSessionLedger {

    enum Kind { GRANT, COMPLETED, NO_SHOW, REVERSAL }

    /**
     * 저장되는 내용. appointmentVersion 은 같은 요청인지 비교하는 데만 쓴다. lessonEndedAt 은 기록할 때의 수업 종료 시각이며,
     * 어떤 등록에서 차감할 수 있는 수업인지를 나중에 예약을 다시 읽지 않고 판단하게 한다.
     */
    record Entry(Kind kind, int quantity, int deducted, String appointmentId, Long appointmentVersion,
                 Instant lessonEndedAt, String reversesId, String reason) {
    }

    /** version 은 이 사건을 기록한 뒤의 원장 버전. */
    record Event(String id, long version, String requestId, Entry entry, Instant createdAt) {
    }

    private final List<Event> events;
    private final List<Event> effective;

    /** @param events 버전 순 */
    PtSessionLedger(List<Event> events) {
        this.events = events;
        Set<String> reversed = events.stream().map(event -> event.entry().reversesId()).filter(Objects::nonNull)
            .collect(Collectors.toSet());
        this.effective = events.stream()
            .filter(event -> event.entry().kind() != Kind.REVERSAL && !reversed.contains(event.id())).toList();
    }

    long version() {
        return events.isEmpty() ? 0 : events.getLast().version();
    }

    Optional<Event> request(String requestId) {
        return events.stream().filter(event -> event.requestId().equals(requestId)).findFirst();
    }

    Optional<Event> event(String eventId) {
        return events.stream().filter(event -> event.id().equals(eventId)).findFirst();
    }

    /** 아직 정정되지 않은 등록이나 수업 결과인지. 정정 자체는 되돌릴 수 없다. */
    boolean effective(Event event) {
        return effective.contains(event);
    }

    /** 유효한 등록이 없으면 null. */
    Long registered() {
        return entries(Kind.GRANT).findAny().isEmpty() ? null
            : entries(Kind.GRANT).mapToLong(Entry::quantity).sum();
    }

    long completed() {
        return entries(Kind.COMPLETED).count();
    }

    long deducted() {
        return entries(Kind.COMPLETED).mapToLong(Entry::deducted).sum();
    }

    Long remaining() {
        Long registered = registered();
        return registered == null ? null : registered - deducted();
    }

    /** 이 시각에 이미 유효한 등록이 있었는지. 없었다면 그때의 수업은 나중 등록에서 차감하지 않는다. */
    boolean registeredBy(Instant time) {
        return grantsBy(time).findAny().isPresent();
    }

    /** 이 등록을 정정하면 이미 차감한 수업이, 그 수업이 끝난 뒤에 등록한 횟수로 넘어가는지. */
    boolean chargeRestsOnlyOn(Event grant) {
        return effective.stream().map(Event::entry).filter(entry -> entry.deducted() > 0)
            .anyMatch(lesson -> grantsBy(lesson.lessonEndedAt()).allMatch(grant::equals));
    }

    private Stream<Event> grantsBy(Instant time) {
        return effective.stream()
            .filter(event -> event.entry().kind() == Kind.GRANT && !event.createdAt().isAfter(time));
    }

    /** 결과가 기록된 예약. 정정하면 다시 빠져 미처리가 된다. */
    Set<String> recordedAppointments() {
        return effective.stream().map(event -> event.entry().appointmentId()).filter(Objects::nonNull)
            .collect(Collectors.toSet());
    }

    private Stream<Entry> entries(Kind kind) {
        return effective.stream().map(Event::entry).filter(entry -> entry.kind() == kind);
    }
}
