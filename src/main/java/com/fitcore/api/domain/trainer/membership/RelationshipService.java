package com.fitcore.api.domain.trainer.membership;

import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.service.TrainerLinkService;
import com.fitcore.api.domain.trainer.membership.MembershipStore.Connection;
import com.fitcore.api.domain.trainer.membership.MembershipStore.Row;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.Action;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.Relationship;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.RelationshipList;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.RelationshipStatus;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.ResumeRequest;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.Transfer;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.TransferRequest;
import com.fitcore.api.domain.trainer.membership.RelationshipContract.TransferStatus;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.share.TrainerShareCleanup;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 승인으로 만든 연결의 일시 중지, 재개, 종료와 트레이너 변경 승인. 연결은 여기서 만들지 않는다 ({@link MembershipService#approve}).
 *
 * <p>중지하면 연결 행은 열린 채로 남고 APPROVED 에서 빠진다. 다른 모듈은 모두 그 판단을 쓰므로 다음 요청부터 막힌다.
 *
 * <p>쓰기는 READ_COMMITTED. 행 잠금을 기다린 뒤에 앞 요청이 커밋한 내용을 봐야 한다. 클래스에 읽기 전용 트랜잭션을 걸지 않는다.
 * {@link #end} 가 부르는 연결 해제가 거기에 참여하면 아무것도 저장되지 않는다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class RelationshipService {
    /** 대소문자나 뒤 공백을 구분하지 않는 DB 비교가 다른 표기의 ID 를 같은 연결로 보지 않게 한다. */
    private static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    /** 다시 시작할 때 회원이 확인하는 안내. 트레이너 기능 이용 동의(V17)와 같은 문구다. */
    private static final ConsentPurpose RESUME_NOTICE = ConsentPurpose.SERVICE;

    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final TrainerMemberships memberships;
    private final TrainerLinkService linkService;
    private final TrainerShareCleanup shareCleanup;
    private final MembershipStore store;

    // ---- 조회 ----

    /** 끝난 연결도 나온다. 끝나지 않은 것이 먼저이고 그 안에서는 최근 것부터다. */
    @Transactional(readOnly = true)
    public RelationshipList list() {
        String userId = currentParty();
        boolean member = trainerAccess.activeMember(userId);
        List<Row> rows = member ? store.listByMember(userId) : store.listByTrainer(userId);
        List<Row> linked = rows.stream().filter(row -> row.linkId() != null).toList();
        List<Row> open = linked.stream().filter(row -> row.status().open()).toList();
        List<Relationship> relationships = linked.stream()
            .map(row -> view(row, userId, member ? open : List.of()))
            .sorted(Comparator.comparing((Relationship shown) -> shown.status() == RelationshipStatus.ENDED)
                .thenComparing(Relationship::startedAt, Comparator.reverseOrder()))
            .toList();
        return new RelationshipList(member ? AccountRole.MEMBER : AccountRole.TRAINER, relationships,
            member ? transfers(rows, open) : List.of(), member ? RESUME_NOTICE.version() : null);
    }

    // ---- 양쪽 ----

    /** 이미 중지했으면 같은 결과를 돌려준다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Relationship pause(String linkId) {
        String userId = currentParty();
        Row found = own(linkId, userId);
        // 연결 해제와 같은 순서로 잠근다. 동의 행이 먼저, 연결이 나중이다.
        shareCleanup.lockConsent(found.memberId());
        store.lockLink(linkId);
        MembershipStatus status = own(linkId, userId).status();
        if (status == MembershipStatus.ACTIVE) {
            store.pauseLink(linkId, LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS));
            shareCleanup.pauseLink(linkId);
        } else if (status != MembershipStatus.PAUSED) {
            throw MembershipException.relationshipEnded();
        }
        return shown(linkId, userId);
    }

    /**
     * 기존 연결 해제와 똑같이 끝낸다. 역할을 잃은 뒤에도 자기 연결은 끝낼 수 있으므로 역할을 확인하지 않는다. 이미 끝났으면 같은
     * 결과를 돌려준다.
     */
    public Relationship end(String linkId) {
        String userId = currentUserId();
        own(linkId, userId);
        linkService.disconnect(linkId);
        return shown(linkId, userId);
    }

    // ---- 회원 ----

    /**
     * 회원이 안내를 다시 확인하고 동의했을 때만 다시 시작한다. 중지한 동안 비운 자리를 다시 얻어야 하고, 그 사이 정원이 줄었으면
     * 줄어든 정원을 따른다. 공유와 허락은 중지할 때 끝났으므로 되살아나지 않는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Relationship resume(String linkId, ResumeRequest request) {
        String memberId = currentMember();
        if (!Boolean.TRUE.equals(request.confirmed()) || request.noticeVersion() == null) {
            throw invalidInput();
        }
        String trainerId = ownAsMember(linkId, memberId).trainerId();
        if (!RESUME_NOTICE.version().equals(request.noticeVersion())) {
            throw MembershipException.noticeChanged();
        }
        store.lockAccounts(trainerId, memberId);
        trainerAccess.requireMember(memberId);
        Optional<Integer> maxMembers = store.lockMaxMembers(trainerId);
        store.lockLink(linkId);

        MembershipStatus status = ownAsMember(linkId, memberId).status();
        if (status == MembershipStatus.PAUSED) {
            // 예전부터 트레이너가 여럿인 회원도 활동 중인 트레이너를 하나보다 늘릴 수는 없다.
            if (store.otherTrainers(trainerId, memberId).stream().anyMatch(other -> !other.paused())) {
                throw MembershipException.memberHasTrainer();
            }
            memberships.requireSeat(trainerId, maxMembers);
            store.resumeLink(linkId);
        } else if (status != MembershipStatus.ACTIVE) {
            throw MembershipException.relationshipEnded();
        }
        return shown(linkId, memberId);
    }

    /**
     * 새 트레이너가 이 신청을 승인하면 지금의 연결을 끝내도 된다고 회원이 승인한다. 여기서는 아무 연결도 바뀌지 않는다.
     * 바로 이 연결에 대한 승인이라 그 사이 트레이너가 바뀌면 쓸 수 없다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Transfer approveTransfer(TransferRequest request) {
        String memberId = currentMember();
        if (!Boolean.TRUE.equals(request.confirmed()) || !validId(request.applicationId())
            || !validId(request.fromLinkId())) {
            throw invalidInput();
        }
        String trainerId = ownApplication(request.applicationId(), memberId).trainerId();
        store.lockAccounts(trainerId, memberId);
        trainerAccess.requireMember(memberId);
        requirePending(request.applicationId());
        List<Connection> current = store.otherTrainers(trainerId, memberId);
        if (current.size() != 1 || !current.getFirst().linkId().equals(request.fromLinkId())) {
            throw MembershipException.transferChanged();
        }
        store.saveTransfer(request.applicationId(), request.fromLinkId());

        Row application = ownApplication(request.applicationId(), memberId);
        return transfer(application, List.of(ownAsMember(request.fromLinkId(), memberId)));
    }

    /** 새 트레이너가 승인하기 전까지 거둘 수 있다. 이미 바뀐 뒤라면 409 로 알린다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void withdrawTransfer(String applicationId) {
        String memberId = currentMember();
        ownApplication(applicationId, memberId);
        requirePending(applicationId);
        store.saveTransfer(applicationId, null);
    }

    // ---- 확인 ----

    /** 당사자가 아니면 없는 연결과 똑같이 404 다. */
    private Row own(String linkId, String userId) {
        if (!validId(linkId)) throw notFound();
        return store.findByLink(linkId)
            .filter(row -> row.trainerId().equals(userId) || row.memberId().equals(userId))
            .orElseThrow(RelationshipService::notFound);
    }

    /** 예전에 트레이너로 맺은 연결은 지금 회원이어도 다시 시작할 수 없다. */
    private Row ownAsMember(String linkId, String memberId) {
        Row row = own(linkId, memberId);
        if (!row.memberId().equals(memberId)) throw notFound();
        return row;
    }

    private Row ownApplication(String applicationId, String memberId) {
        if (!validId(applicationId)) throw notFound();
        return store.find(applicationId).filter(row -> row.memberId().equals(memberId))
            .orElseThrow(RelationshipService::notFound);
    }

    /** 신청 행을 커밋까지 잠근다. */
    private void requirePending(String applicationId) {
        if (store.lock(applicationId).filter(row -> row.status() == MembershipStatus.PENDING).isEmpty()) {
            throw MembershipException.invalidState();
        }
    }

    private String currentParty() {
        String userId = currentUserId();
        if (!trainerAccess.activeMember(userId) && !trainerAccess.activeTrainer(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return userId;
    }

    private String currentMember() {
        String userId = currentUserId();
        trainerAccess.requireMember(userId);
        return userId;
    }

    private String currentUserId() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return userId;
    }

    // ---- 응답 ----

    /** 바꾼 뒤의 상태. */
    private Relationship shown(String linkId, String userId) {
        Row row = own(linkId, userId);
        List<Row> open = !row.memberId().equals(userId) ? List.of() : store.listByMember(userId).stream()
            .filter(other -> other.linkId() != null && other.status().open()).toList();
        return view(row, userId, open);
    }

    /** @param open 이 회원의 끝나지 않은 연결 모두. 트레이너에게는 알리지 않으므로 비워 둔다. */
    private static Relationship view(Row row, String viewerId, List<Row> open) {
        boolean member = row.memberId().equals(viewerId);
        RelationshipStatus status = switch (row.status()) {
            case ACTIVE -> RelationshipStatus.ACTIVE;
            case PAUSED -> RelationshipStatus.PAUSED;
            default -> RelationshipStatus.ENDED;
        };
        boolean ended = status == RelationshipStatus.ENDED;
        List<Action> actions = new ArrayList<>();
        if (status == RelationshipStatus.ACTIVE) actions.add(Action.PAUSE);
        if (status == RelationshipStatus.PAUSED && member
            && open.stream().noneMatch(other -> other.status() == MembershipStatus.ACTIVE)) {
            actions.add(Action.RESUME);
        }
        if (!ended) actions.add(Action.END);
        return new Relationship(row.linkId(), status,
            member ? MembershipService.trainerAlias(row) : MembershipService.memberAlias(row), instant(row.linkedAt()),
            status == RelationshipStatus.PAUSED ? instant(row.pausedAt()) : null, ended ? instant(row.revokedAt()) : null,
            !ended && open.size() > 1, List.copyOf(actions));
    }

    private static List<Transfer> transfers(List<Row> rows, List<Row> open) {
        return open.isEmpty() ? List.of() : rows.stream()
            .filter(row -> row.status() == MembershipStatus.PENDING)
            .map(row -> transfer(row, open)).toList();
    }

    private static Transfer transfer(Row application, List<Row> open) {
        Row from = open.size() == 1 ? open.getFirst() : null;
        boolean approved = from != null && from.linkId().equals(application.transferLinkId());
        return new Transfer(application.applicationId(), MembershipService.trainerAlias(application),
            from == null ? null : from.linkId(), from == null ? null : MembershipService.trainerAlias(from),
            approved ? TransferStatus.APPROVED : TransferStatus.APPROVAL_REQUIRED);
    }

    private static Instant instant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    private static boolean validId(String id) {
        return id != null && id.matches(ID);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }

    private static BusinessException invalidInput() {
        return new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }
}
