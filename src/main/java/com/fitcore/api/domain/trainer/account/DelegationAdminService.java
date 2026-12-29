package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSummary;
import com.fitcore.api.domain.trainer.account.DelegationStore.Grant;
import com.fitcore.api.domain.trainer.account.DelegationStore.Invite;
import com.fitcore.api.domain.trainer.account.DelegationViews.AuditPage;
import com.fitcore.api.domain.trainer.account.DelegationViews.DelegationAction;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantView;
import com.fitcore.api.domain.trainer.account.DelegationViews.InviteCreated;
import com.fitcore.api.domain.trainer.account.DelegationViews.InviteView;
import com.fitcore.api.domain.trainer.account.DelegationViews.Overview;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.global.auth.email.EmailAddress;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 소유자의 초대와 권한 관리. SecurityConfig 의 경로 규칙과 별도로 모든 메서드가 소유자인지 확인한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class DelegationAdminService {
    static final Duration INVITE_VALID_FOR = Duration.ofHours(24);
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 50;

    private final TrainerAccess trainerAccess;
    private final AccountAccessStore accounts;
    private final DelegationStore store;
    private final DelegationAccess access;
    private final DelegationSecrets secrets;

    @Transactional(readOnly = true)
    public Overview overview(String actorId) {
        trainerAccess.requireOwner(actorId);
        List<Grant> grants = store.grants();
        Map<String, AdminAccountSummary> people =
            accounts.findSummaries(grants.stream().map(Grant::userId).distinct().toList(), null);
        Instant now = Instant.now();
        return new Overview(
            grants.stream().map(grant -> {
                AdminAccountSummary person = people.get(grant.userId()); // 탈퇴하고 정리 전인 계정은 없다.
                return new GrantView(grant.grantId(), grant.userId(), person == null ? null : person.nickname(),
                    person == null ? "***" : person.maskedEmail(), grant.grantType(), access.live(grant), grant.grantedAt());
            }).toList(),
            store.invites().stream().map(invite -> new InviteView(invite.inviteId(), invite.maskedEmail(),
                invite.grantType(), invite.createdAt(), invite.expiresAt(), !now.isBefore(invite.expiresAt()))).toList());
    }

    /**
     * 이메일 하나에 권한 하나를 초대한다. 이 이메일의 계정이 있는지는 알리지 않는다. 메일은 보내지 않고 토큰을 소유자에게만 돌려준다.
     * 같은 이메일과 권한의 예전 초대는 취소된다. 동시에 초대하면 유일 제약 때문에 하나만 성공한다.
     *
     * <p>이메일 로그인으로 쓸 수 있는 주소만 받는다. 비슷한 글자를 쓴 주소가 소문자로 바뀌면서 다른 주소가 되지 않게 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InviteCreated invite(String actorId, String email, GrantType type) {
        trainerAccess.requireOwner(actorId);
        if (EmailAddress.normalize(email).isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        Instant now = now();
        String emailMac = secrets.emailMac(email);
        store.lockInviteFor(emailMac, type).ifPresent(earlier -> cancel(earlier, actorId, now));

        String token = secrets.newToken();
        Invite invite = new Invite(UUID.randomUUID().toString(), emailMac, AccountAccessStore.maskEmail(email),
            type, actorId, now, now.plus(INVITE_VALID_FOR), null, null);
        store.insertInvite(invite, DelegationSecrets.hash(token));
        store.audit(DelegationAction.INVITE_CREATED, type, invite.inviteId(), actorId, null, now);
        log.info("event=delegation_invited type={}", type);
        return new InviteCreated(invite.inviteId(), token, invite.maskedEmail(), type, invite.expiresAt());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void cancelInvite(String actorId, String inviteId) {
        trainerAccess.requireOwner(actorId);
        cancel(store.lockInviteById(inviteId).orElseThrow(DelegationException::inviteNotFound), actorId, now());
    }

    /** 다음 요청부터 바로 막힌다. 남은 권한이 없으면 인증 앱도 지워, 다시 초대받을 때 새로 등록하게 한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(String actorId, String grantId) {
        trainerAccess.requireOwner(actorId);
        Grant grant = store.findGrant(grantId).orElseThrow(DelegationException::grantNotFound);
        PtSessionLocks.acquire(() -> accounts.lock(grant.userId())); // 탈퇴한 계정이면 잠글 행이 없다.
        if (!store.deleteGrant(grantId)) {
            throw DelegationException.grantNotFound(); // 잠금을 기다리는 동안 취소됐거나 새 초대로 바뀌었다.
        }
        if (access.liveGrants(grant.userId()).isEmpty()) {
            store.deleteMfa(grant.userId());
        }
        store.audit(DelegationAction.GRANT_REVOKED, grant.grantType(), null, actorId, grant.userId(), now());
        log.info("event=delegation_revoked type={}", grant.grantType());
    }

    @Transactional(readOnly = true)
    public AuditPage audit(String actorId, Integer page, Integer size) {
        trainerAccess.requireOwner(actorId);
        int limit = size == null ? DEFAULT_SIZE : Math.min(MAX_SIZE, Math.max(1, size));
        long offset = page == null ? 0 : (long) Math.max(0, page) * limit;
        return new AuditPage(store.auditPage(limit, offset), store.auditCount());
    }

    private void cancel(Invite invite, String actorId, Instant now) {
        store.deleteInvite(invite.inviteId());
        store.audit(DelegationAction.INVITE_CANCELLED, invite.grantType(), invite.inviteId(), actorId, null, now);
    }

    /** DB 에 저장되는 정밀도로 맞춰 응답과 다음 조회의 시각이 같게 한다. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
