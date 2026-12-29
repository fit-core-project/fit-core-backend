package com.fitcore.api.domain.trainer.invitation;

import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.account.InvitedTrainers;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.invitation.InvitationStore.Account;
import com.fitcore.api.domain.trainer.invitation.InvitationStore.Invitation;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.ApplicationQr;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Claimed;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Issued;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Listed;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Pending;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Preview;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Result;
import com.fitcore.api.domain.trainer.invitation.InvitationViews.Status;
import com.fitcore.api.domain.trainer.membership.InvitedMemberships;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 초대 발급과 사용. 초대를 쓰는 일과 그 결과(역할, 연결, 신청)는 한 트랜잭션이라 실패하면 코드도 쓰지 않은 상태로 남는다.
 *
 * <p>쓰기는 READ_COMMITTED 를 쓴다. 행 잠금을 기다린 뒤에는 앞 요청이 커밋한 내용을 봐야 한다 (MembershipService 와 같다).
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class InvitationService {
    private static final long LINK_DAYS = 7;
    /** 가입하고 동의할 때까지 적어도 이만큼은 남겨 둔다. */
    private static final long FINISH_HOURS = 24;

    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final InvitationStore store;
    private final InvitedTrainers trainers;
    private final InvitedMemberships memberships;
    private final MembershipService membershipService;

    @Value("${app.frontend-url:http://localhost:3000}")
    private String frontendUrl;

    // ---- 초대하는 사람 ----

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Issued issue(InvitationKind kind) {
        if (kind == null || kind == InvitationKind.APPLICATION) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        Account actor = lockIssuer(kind);
        String code = InvitationCodes.generate();
        String id = UUID.randomUUID().toString();
        LocalDateTime now = utcNow();
        LocalDateTime expiresAt = now.plusDays(LINK_DAYS);
        store.insert(id, kind, actor, code, now, expiresAt);
        return new Issued(id, kind, code, url(code), toInstant(expiresAt));
    }

    public List<Listed> list() {
        String actorId = currentUserId();
        long epoch = trainerAccess.epoch(actorId);
        if (!trainerAccess.activeTrainer(actorId)) {
            trainerAccess.requireOwner(actorId);
        }
        LocalDateTime now = utcNow();
        return store.listByActor(actorId).stream().map(invitation -> new Listed(invitation.id(), invitation.kind(),
            status(invitation, epoch, now), toInstant(invitation.createdAt()), toInstant(invitation.expiresAt()))).toList();
    }

    /** 여러 번 호출해도 된다. 이미 연결됐거나 트레이너가 된 초대는 되돌릴 수 없다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(String invitationId) {
        String actorId = currentUserId();
        store.find(invitationId)
            .filter(found -> found.actorId().equals(actorId) && found.kind() != InvitationKind.APPLICATION)
            .orElseThrow(InvitationException::notFound);
        Invitation invitation = store.lock(invitationId).orElseThrow(InvitationException::notFound);
        if (invitation.completedAt() != null) {
            throw InvitationException.alreadyUsed();
        }
        store.revoke(invitationId, utcNow());
    }

    public ApplicationQr applicationQr() {
        String trainerId = currentUserId();
        long epoch = trainerAccess.epoch(trainerId);
        trainerAccess.requireTrainer(trainerId);
        return store.openQr(trainerId).filter(qr -> qr.actorEpoch() == epoch)
            .map(qr -> new ApplicationQr(qr.id(), qr.qrCode(), url(qr.qrCode()), toInstant(qr.createdAt())))
            .orElseThrow(InvitationException::notFound);
    }

    /** 이전 QR 은 이 순간부터 다시 쓸 수 없다. 이미 들어온 신청은 그대로 남는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApplicationQr replaceApplicationQr() {
        Account trainer = lockIssuer(InvitationKind.APPLICATION);
        LocalDateTime now = utcNow();
        store.openQr(trainer.userId()).ifPresent(previous -> store.revoke(previous.id(), now));
        String code = InvitationCodes.generate();
        String id = UUID.randomUUID().toString();
        store.insert(id, InvitationKind.APPLICATION, trainer, code, now, null);
        return new ApplicationQr(id, code, url(code), toInstant(now));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeApplicationQr() {
        String trainerId = currentUserId();
        store.lockAccount(trainerId);
        trainerAccess.requireTrainer(trainerId);
        store.openQr(trainerId).ifPresent(qr -> store.revoke(qr.id(), utcNow()));
    }

    // ---- 초대받은 사람 ----

    /** 로그인하지 않아도 볼 수 있다. 코드를 쓰지 않는다. */
    public Preview preview(String code) {
        Invitation invitation = store.findByHash(InvitationCodes.hash(code))
            .filter(found -> found.revokedAt() == null && found.claimedAt() == null && !found.expired(utcNow()))
            .orElseThrow(InvitationException::invalid);
        Account actor = store.account(invitation.actorId()).filter(found -> issuerValid(invitation, found))
            .orElseThrow(InvitationException::invalid);
        return new Preview(invitation.kind(), inviterName(invitation, actor), toInstant(invitation.expiresAt()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Claimed claim(String code, String serviceConsentVersion) {
        String userId = currentMember();
        Invitation found = store.findByHash(InvitationCodes.hash(code)).orElseThrow(InvitationException::invalid);
        return use(found, userId, serviceConsentVersion);
    }

    /** 가입하면서 쓴 회원 초대와 신청 QR 중 동의만 남은 것 */
    public List<Pending> pending() {
        String userId = currentUserId();
        long epoch = trainerAccess.epoch(userId);
        trainerAccess.requireMember(userId);
        LocalDateTime now = utcNow();
        return Stream.concat(store.listReserved(userId).stream(), store.qrSignup(userId).stream())
            .filter(invitation -> invitation.revokedAt() == null && invitation.completedAt() == null
                && !invitation.expired(now) && invitation.userEpoch() == epoch)
            .flatMap(invitation -> store.account(invitation.actorId()).filter(actor -> issuerValid(invitation, actor))
                .map(actor -> new Pending(invitation.id(), invitation.kind(), inviterName(invitation, actor),
                    toInstant(invitation.expiresAt()))).stream())
            .toList();
    }

    /** QR 의 ID 는 여러 사람이 함께 쓰므로, 그 QR 로 가입한 본인에게만 있는 초대로 다룬다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Claimed accept(String invitationId, String serviceConsentVersion) {
        String userId = currentMember();
        Invitation found = store.find(invitationId).filter(invitation -> invitation.claimedBy(userId))
            .or(() -> store.qrSignup(userId).filter(signup -> signup.id().equals(invitationId)))
            .orElseThrow(InvitationException::notFound);
        return use(found, userId, serviceConsentVersion);
    }

    /**
     * 가입 트랜잭션에서 SignupInvitation 이 부른다. 새 회원은 아직 SERVICE 에 동의하지 않았고, 동의는 그 전의 연결을 모두
     * 닫으므로 회원 초대는 여기서 연결하지 않고 이 사용자에게 묶어 두기만 한다. QR 도 어느 QR 로 가입했는지만 남기고 신청은
     * 동의한 뒤에 만든다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void claimAtSignup(String code, String userId) {
        Invitation found = store.findByHash(InvitationCodes.hash(code)).orElseThrow(InvitationException::invalid);
        Locked locked = lock(found, userId);
        Invitation invitation = locked.invitation();
        LocalDateTime now = utcNow();
        requireUsable(locked, now);
        switch (invitation.kind()) {
            case TRAINER -> grantTrainer(locked, now);
            case MEMBER -> {
                memberships.requireSeat(invitation.actorId());
                LocalDateTime finishBy = now.plusHours(FINISH_HOURS);
                store.reserve(invitation.id(), locked.user(), now,
                    finishBy.isAfter(invitation.expiresAt()) ? finishBy : invitation.expiresAt());
            }
            case APPLICATION -> store.insertQrSignup(invitation.id(), locked.user(), now);
        }
    }

    // ----

    /** 잠근 뒤에 읽은 값이다. */
    private record Locked(Invitation invitation, Account user) {
    }

    private Claimed use(Invitation found, String userId, String serviceConsentVersion) {
        Locked locked = lock(found, userId);
        Invitation invitation = locked.invitation();
        LocalDateTime now = utcNow();
        if (invitation.kind() == InvitationKind.TRAINER) {
            requireUsable(locked, now);
            grantTrainer(locked, now);
            return new Claimed(Result.TRAINER_GRANTED, true, null);
        }

        boolean qr = invitation.kind() == InvitationKind.APPLICATION;
        String trainerId = invitation.actorId();
        Optional<InvitedMemberships.Open> open = memberships.open(trainerId, userId);
        // 응답을 받지 못해 다시 보낸 요청은 같은 연결이나 신청을 돌려준다. 그 사이 끝났으면 쓴 초대로 되살리지 않는다.
        // 쓴 회원 초대로는 그 뒤에 따로 낸 신청도 승인하지 않는다.
        boolean repeated = invitation.completedAt() != null && invitation.claimedBy(userId)
            && open.filter(current -> qr || !current.pending()).isPresent();
        if (!repeated) {
            requireUsable(locked, now);
        }
        open.ifPresent(InvitedMemberships.Open::requireNotPaused);
        if (qr) {
            // 코드로 직접 신청했어도 가입하면서 남긴 기록은 여기서 끝난다.
            store.completeQrSignup(invitation.id(), userId, now);
        }
        if (open.filter(InvitedMemberships.Open::linked).isPresent()) {
            return claimed(Result.MEMBER_LINKED, open.get().applicationId());
        }
        if (qr) {
            String applicationId = open.map(InvitedMemberships.Open::applicationId).orElseGet(() -> {
                memberships.requireConsent(userId, serviceConsentVersion);
                return memberships.apply(trainerId, userId);
            });
            return claimed(Result.APPLICATION_PENDING, applicationId);
        }
        memberships.requireConsent(userId, serviceConsentVersion);
        String applicationId = memberships.link(trainerId, userId);
        store.complete(invitation.id(), locked.user(), now);
        return claimed(Result.MEMBER_LINKED, applicationId);
    }

    private void grantTrainer(Locked locked, LocalDateTime now) {
        store.complete(locked.invitation().id(), locked.user(), now);
        trainers.grant(locked.invitation().actorId(), locked.user().userId());
    }

    /**
     * 두 계정과 초대 행을 차례로 잠그고, 쓰려는 사람이 일반 회원이고 초대한 사람의 권한이 그대로인지 확인한다.
     * 계정은 함께 쓰는 모듈과 같은 순서로 잠근다. 소유자는 회원 다음에(AccountAdminService), 트레이너와 회원은 ID 순이다.
     */
    private Locked lock(Invitation found, String userId) {
        String actorId = found.actorId();
        Stream<String> order = found.kind() == InvitationKind.TRAINER
            ? Stream.of(userId, actorId) : Stream.of(userId, actorId).sorted();
        List<Account> accounts = order.distinct().map(store::lockAccount).flatMap(Optional::stream).toList();

        Account user = accounts.stream().filter(account -> account.userId().equals(userId)).findFirst()
            .filter(account -> account.active() && account.role() == AccountRole.MEMBER && !account.sandbox())
            .filter(account -> !trainers.owner(userId))
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_DENIED));
        // 가입 기록은 이 계정을 잠근 요청만 바꾸므로 QR 행까지 잠근 뒤에 다시 읽는다.
        Invitation invitation = store.lock(found.id())
            .flatMap(row -> found.fromQrSignup() ? store.qrSignup(userId) : Optional.of(row))
            .orElseThrow(InvitationException::invalid);
        accounts.stream().filter(account -> account.userId().equals(actorId)).findFirst()
            .filter(actor -> issuerValid(invitation, actor))
            .orElseThrow(InvitationException::invalid);
        return new Locked(invitation, user);
    }

    /** 아직 아무도 쓰지 않았거나, 이 사용자가 가입하면서 묶어 둔 초대인지 */
    private static void requireUsable(Locked locked, LocalDateTime now) {
        Invitation invitation = locked.invitation();
        boolean mine = invitation.claimedAt() == null
            || invitation.claimedBy(locked.user().userId()) && invitation.userEpoch() == locked.user().epoch();
        if (invitation.revokedAt() != null || invitation.completedAt() != null || !mine || invitation.expired(now)) {
            throw InvitationException.invalid();
        }
    }

    /**
     * 초대한 뒤로 역할이나 상태가 바뀐 적이 없는지. 되돌아왔더라도 epoch 가 달라 되살아나지 않는다. 트레이너는 소유자만
     * 초대하고, 회원은 트레이너와 트레이너로도 일하는 소유자가 초대한다 (TrainerAccess.activeTrainer).
     */
    private boolean issuerValid(Invitation invitation, Account actor) {
        boolean owner = actor.role() == AccountRole.ADMIN && trainers.owner(actor.userId());
        return actor.active() && !actor.sandbox() && actor.epoch() == invitation.actorEpoch()
            && (owner || invitation.kind() != InvitationKind.TRAINER && actor.role() == AccountRole.TRAINER);
    }

    /** 잠근 뒤에 권한을 확인하므로 초대에 남는 epoch 는 권한이 있던 때의 값이다. */
    private Account lockIssuer(InvitationKind kind) {
        String actorId = currentUserId();
        Account actor = store.lockAccount(actorId).filter(account -> !account.sandbox())
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_DENIED));
        if (kind == InvitationKind.TRAINER) {
            trainerAccess.requireOwner(actorId);
        } else {
            trainerAccess.requireTrainer(actorId);
        }
        memberships.limitIssue(actorId);
        return actor;
    }

    /** 회원이 자기 신청 목록에서 보는 것과 같은 내용이다. */
    private Claimed claimed(Result result, String applicationId) {
        return new Claimed(result, false, membershipService.applications().stream()
            .filter(membership -> membership.applicationId().equals(applicationId)).findFirst()
            .orElseThrow(InvitationException::notFound));
    }

    private static Status status(Invitation invitation, long epoch, LocalDateTime now) {
        if (invitation.completedAt() != null) {
            return Status.COMPLETED;
        }
        if (invitation.revokedAt() != null || invitation.actorEpoch() != epoch) {
            return Status.REVOKED;
        }
        if (invitation.expired(now)) {
            return Status.EXPIRED;
        }
        return invitation.claimedAt() != null ? Status.CLAIMED : Status.ACTIVE;
    }

    /** 트레이너 초대에는 소유자의 별칭을 알리지 않는다. 회원 초대에 보이는 트레이너의 별칭은 MembershipService 와 같은 방식으로 한 줄로 정리한다. */
    private static String inviterName(Invitation invitation, Account actor) {
        if (invitation.kind() == InvitationKind.TRAINER) {
            return "Fit Core";
        }
        String alias = actor.nickname() == null ? "" : actor.nickname().replaceAll("[\\p{C}\\s]+", " ").strip();
        return alias.isEmpty() ? "트레이너" : alias;
    }

    private String currentMember() {
        String userId = currentUserId();
        trainerAccess.requireMember(userId);
        memberships.limitClaim(userId);
        return userId;
    }

    private String currentUserId() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return userId;
    }

    /** 코드는 # 뒤에 실어 서버와 접근 로그에 남지 않게 한다. */
    private String url(String code) {
        return frontendUrl.replaceAll("/+$", "") + "/invite#code=" + code;
    }

    private static Instant toInstant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    /** DATETIME 컬럼은 소수 초를 저장하지 않으므로 초 단위로 맞춘다. */
    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }
}
