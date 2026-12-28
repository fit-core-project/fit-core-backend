package com.fitcore.api.domain.trainer.pt;

import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.CreateRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.DecisionRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.RescheduleRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentStore.Appointment;
import com.fitcore.api.domain.trainer.pt.PtAppointmentStore.Status;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * PT 일정. 트레이너가 제안하고 회원이 수락한다. 시간을 바꾸면 다시 수락받아야 한다.
 *
 * <p>권한은 요청마다 TrainerLinks 로 다시 확인한다. 양쪽의 활성 역할과 epoch, 해제되지 않은 연결, 트레이너의 승인, 회원의
 * SERVICE 동의가 모두 유효해야 열린다. 일정은 연결 ID 에 묶여 있어 다시 연결해도 예전 일정은 보이지 않는다.
 *
 * <p>빈은 두 플래그가 모두 켜졌을 때만 있다. 다른 모듈은 ObjectProvider 로 받아야 한다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"fit.trainer.enabled", "fit.trainer.pt.enabled"}, havingValue = "true")
public class PtAppointmentService {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int MAX_RANGE_DAYS = 42;
    /** 대소문자나 뒤 공백을 구분하지 않는 DB 비교가 다른 표기의 ID 를 같은 연결이나 일정으로 보지 않게 한다. */
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private final SecurityUtils securityUtils;
    private final TrainerLinks links;
    private final PtAppointmentStore store;

    private Clock clock = Clock.system(KST);

    private enum Role { TRAINER, MEMBER }

    private record Party(String trainerId, String memberId, Role role) {
    }

    /** 로그인한 당사자가 보는 일정. from 과 to 를 모두 포함해 최대 42일이다. 끝난 상태의 일정도 나온다. */
    @Transactional(readOnly = true)
    public List<PtAppointmentView> list(String linkId, LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MAX_RANGE_DAYS) {
            throw error(HttpStatus.BAD_REQUEST);
        }
        requireParty(linkId);
        return store.list(linkId, from, to).stream().map(PtAppointmentService::view).toList();
    }

    // 쓰기는 READ_COMMITTED. MariaDB 기본값에서는 잠금을 기다린 뒤에도 앞 요청이 커밋한 예약과 철회가 보이지 않는다.

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PtAppointmentView create(String linkId, CreateRequest request) {
        PtSlot slot = PtSlot.parse(request.date(), request.startTime(), request.endTime());
        Party party = lock(linkId, Role.TRAINER);
        if (!slot.inFuture(now())) throw error(HttpStatus.BAD_REQUEST);
        Appointment created = new Appointment(UUID.randomUUID().toString(), linkId, slot, Status.PENDING, 1);
        requireFree(party, created);
        store.insert(created, party.trainerId(), party.memberId());
        return view(created);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PtAppointmentView reschedule(String linkId, String id, RescheduleRequest request) {
        long version = version(request.version());
        PtSlot slot = PtSlot.parse(request.date(), request.startTime(), request.endTime());
        Party party = lock(linkId, Role.TRAINER);
        Appointment active = current(linkId, id, version, Status.PENDING, Status.CONFIRMED);
        requireNotEnded(active);
        Appointment moved = active.changed(Status.PENDING, slot);
        if (!slot.inFuture(now())) throw error(HttpStatus.BAD_REQUEST);
        requireFree(party, moved);
        return save(moved);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PtAppointmentView accept(String linkId, String id, DecisionRequest request) {
        long version = version(request.version());
        Party party = lock(linkId, Role.MEMBER);
        Appointment pending = current(linkId, id, version, Status.PENDING);
        // 이미 시작한 제안은 확정할 수 없다. 자리는 제안할 때 잡아 두었지만 확정 직전에 한 번 더 본다.
        if (!pending.slot().inFuture(now())) throw error(HttpStatus.CONFLICT);
        requireFree(party, pending);
        return save(pending.changed(Status.CONFIRMED, pending.slot()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PtAppointmentView decline(String linkId, String id, DecisionRequest request) {
        long version = version(request.version());
        lock(linkId, Role.MEMBER);
        // 끝난 제안도 거절할 수 있다. 시작한 뒤에는 확정될 수 없어 수업 기록과 만나지 않는다.
        Appointment pending = current(linkId, id, version, Status.PENDING);
        return save(pending.changed(Status.DECLINED, pending.slot()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PtAppointmentView cancel(String linkId, String id, DecisionRequest request) {
        long version = version(request.version());
        lock(linkId, null);
        Appointment active = current(linkId, id, version, Status.PENDING, Status.CONFIRMED);
        requireNotEnded(active);
        return save(active.changed(Status.CANCELLED, active.slot()));
    }

    // ---- 권한 ----

    /** 끝난 연결과 남의 연결은 없는 연결과 똑같이 404 다. */
    private Party requireParty(String linkId) {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) throw error(HttpStatus.FORBIDDEN);
        if (linkId == null || !linkId.matches(ID)) throw error(HttpStatus.NOT_FOUND);
        String trainerId;
        String memberId;
        try {
            trainerId = links.trainerId(linkId);
            memberId = links.memberId(linkId);
        } catch (BusinessException e) {
            // 그대로 두면 본문의 코드가 아래의 404 와 달라, 외부인이 연결이 살아 있는지 알 수 있다.
            throw error(HttpStatus.NOT_FOUND);
        }
        if (trainerId.equals(memberId)) throw error(HttpStatus.NOT_FOUND);
        if (trainerId.equals(userId)) return new Party(trainerId, memberId, Role.TRAINER);
        if (memberId.equals(userId)) return new Party(trainerId, memberId, Role.MEMBER);
        throw error(HttpStatus.NOT_FOUND);
    }

    /** @param role 이 동작을 할 수 있는 역할. null 이면 양쪽 모두 */
    private Party requireRole(String linkId, Role role) {
        Party party = requireParty(linkId);
        if (role != null && party.role() != role) throw error(HttpStatus.FORBIDDEN);
        return party;
    }

    /**
     * 당사자가 아닌 사람이 남의 행을 잠그지 못하게 먼저 확인하고, 잠근 뒤에 다시 확인한다. 먼저 끝난 철회는 여기서 404 가
     * 되고, 나중에 온 철회는 이 쓰기가 끝난 뒤에 커밋된다.
     */
    private Party lock(String linkId, Role role) {
        Party party = requireRole(linkId, role);
        store.lockAccountsAndLink(party.trainerId(), party.memberId(), linkId);
        requireRole(linkId, role);
        store.lockParticipants(party.trainerId(), party.memberId());
        return party;
    }

    // ---- 규칙 ----

    /** 끝난 연결에 남은 일정은 자리를 차지하지 않는다. 한 번 끝난 연결은 다시 유효해지지 않는다. */
    private void requireFree(Party party, Appointment wanted) {
        if (store.overlappingLinkIds(party.trainerId(), party.memberId(), wanted.id(), wanted.slot()).stream()
            .anyMatch(links::active)) {
            throw error(HttpStatus.CONFLICT);
        }
    }

    /**
     * 끝난 수업은 완료나 불참으로만 정리한다. 이미 기록했는지는 보지 않는다. 기록하기 전에 옮기거나 취소하면 정산을 피할 수
     * 있기 때문이다. 옮길 시간이 아니라 저장된 시간을 본다.
     */
    private void requireNotEnded(Appointment locked) {
        if (locked.slot().ended(now())) throw error(HttpStatus.CONFLICT);
    }

    /** 커밋할 때까지 일정 행을 잠근다. */
    private Appointment current(String linkId, String id, long version, Status... allowed) {
        if (id == null || !id.matches(ID)) throw error(HttpStatus.NOT_FOUND);
        Appointment found = store.lockAppointment(linkId, id).orElseThrow(() -> error(HttpStatus.NOT_FOUND));
        if (found.version() != version || !List.of(allowed).contains(found.status())) {
            throw error(HttpStatus.CONFLICT);
        }
        return found;
    }

    /** 잠금을 기다리는 동안 시간이 지날 수 있으므로 잠근 뒤에 부른다. */
    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), KST);
    }

    private PtAppointmentView save(Appointment changed) {
        if (!store.update(changed)) throw error(HttpStatus.CONFLICT);
        return view(changed);
    }

    /** JSON 정수만 Integer 나 Long 으로 들어온다. 문자열, 소수, 누락, 범위를 넘는 수는 다른 타입이거나 null 이다. */
    private static long version(Object value) {
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        throw error(HttpStatus.BAD_REQUEST);
    }

    private static PtAppointmentView view(Appointment appointment) {
        PtSlot slot = appointment.slot();
        return new PtAppointmentView(appointment.id(), appointment.linkId(), slot.date().toString(),
            slot.start().toString(), slot.end().toString(), appointment.status().name(), appointment.version());
    }

    /** 식별자나 이유를 담지 않는다. 전역 처리기가 상태 코드만 있는 응답으로 바꾼다. */
    private static ResponseStatusException error(HttpStatus status) {
        return new ResponseStatusException(status);
    }
}
