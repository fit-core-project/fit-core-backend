package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.DelegationStore.Grant;
import com.fitcore.api.domain.trainer.account.DelegationStore.Invite;
import com.fitcore.api.domain.trainer.account.DelegationStore.Mfa;
import com.fitcore.api.domain.trainer.account.DelegationViews.Activated;
import com.fitcore.api.domain.trainer.account.DelegationViews.DelegationAction;
import com.fitcore.api.domain.trainer.account.DelegationViews.Enrollment;
import com.fitcore.api.domain.trainer.account.DelegationViews.GrantType;
import com.fitcore.api.domain.trainer.account.DelegationViews.Preview;
import com.fitcore.api.domain.trainer.account.DelegationViews.Verified;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 초대받은 사람이 권한을 받고 MFA 를 확인한다. 초대 토큰, 지정한 이메일의 로그인, 인증 앱의 코드가 모두 있어야 권한이 생긴다.
 *
 * <p>지정한 이메일은 계정에 연결된 이메일 로그인(V40)하고만 비교한다. 메일함을 확인해야만 생기는 로그인이기 때문이다.
 * 프로필의 이메일은 소셜 제공자가 확인하지 않은 값일 수 있어 보지 않는다. 이메일만으로는 아무 권한도 주지 않는다.
 * 역할(account_role)은 바꾸지 않으므로 기존 로그인, 연결, 동의, 기록이 그대로 남는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DelegationService {
    static final String ISSUER = "FitCore";
    static final int MAX_FAILURES = 5;
    static final Duration LOCKED_FOR = Duration.ofMinutes(15);

    private final AccountAccessStore accounts;
    private final DelegationStore store;
    private final DelegationAccess access;
    private final DelegationSecrets secrets;
    private final OwnerLinkStore logins;

    /** 로그인 전에 어느 이메일로 로그인할지 알려 준다. 토큰을 가진 사람에게만 답하고 아무것도 바꾸지 않는다. */
    @Transactional(readOnly = true)
    public Preview preview(String token) {
        Invite invite = store.findInvite(DelegationSecrets.hash(token)).orElseThrow(DelegationException::inviteInvalid);
        requireUsable(invite);
        return new Preview(invite.grantType(), invite.maskedEmail(), invite.expiresAt());
    }

    /**
     * 이메일 가입 트랜잭션에서 사용자와 이메일 로그인을 넣은 다음 부른다. 초대를 이 사용자에게 묶기만 하고 권한은 주지 않는다.
     * 권한은 같은 토큰으로 enroll 과 activate 를 마쳐야 생긴다. 가입이 되돌아가면 초대도 쓰지 않은 것이 된다.
     *
     * @return 이 사용자의 확인된 이메일로 온, 가입에 쓴 적 없는 유효한 초대가 아니면 false. 그때는 아무것도 바꾸지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean claimAtSignup(String token, String userId) {
        if (!token.matches(DelegationViews.TOKEN)) {
            return false;
        }
        Optional<Invite> invite = store.lockInvite(DelegationSecrets.hash(token))
            .filter(found -> found.signedUpAt() == null && fromActiveOwner(found) && !expired(found))
            .filter(found -> sentTo(found, userId));
        invite.ifPresent(found -> {
            store.recordSignup(found.inviteId(), userId, now());
            log.info("event=delegation_signup type={}", found.grantType());
        });
        return invite.isPresent();
    }

    /**
     * 인증 앱에 넣을 비밀 값을 만든다. 코드를 확인하기 전에는 초대도 권한도 그대로다.
     *
     * <p>유효한 권한이 있는 사람의 인증 앱은 여기서 바꿀 수 없다. 권한이 모두 끝난 뒤의 예전 앱은 새 초대로 다시 등록한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Enrollment enroll(Authentication authentication, String token) {
        PrincipalDetails login = requireKnownLogin(authentication);
        String userId = lockAccount(login).userId();
        Invite invite = lockInvite(token, userId);

        boolean inUse = store.findMfa(userId).filter(Mfa::confirmed)
            .flatMap(mfa -> secrets.open(userId, mfa.sealedSecret())).isPresent();
        if (inUse && !access.liveGrants(userId).isEmpty()) {
            return new Enrollment(true, null, null, ISSUER);
        }
        byte[] secret = secrets.newTotpSecret();
        store.startMfa(userId, secrets.seal(userId, secret));
        String text = DelegationTotp.base32(secret);
        return new Enrollment(false, text, otpauthUri(invite.maskedEmail(), text), ISSUER);
    }

    /** 코드가 맞으면 초대를 써 버리고 권한을 준다. 틀린 횟수는 거절해도 남아야 하므로 이 예외로는 롤백하지 않는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = DelegationException.class)
    public Activated activate(Authentication authentication, String token, String code) {
        PrincipalDetails login = requireKnownLogin(authentication);
        AccountSnapshot account = lockAccount(login);
        Invite invite = lockInvite(token, account.userId());
        Instant now = now();
        Instant verifiedUntil = verify(login, code, now);

        store.deleteInvite(invite.inviteId());
        store.replaceGrant(new Grant(UUID.randomUUID().toString(), account.userId(), invite.grantType(),
            invite.invitedBy(), account.epoch(), now));
        store.audit(DelegationAction.GRANT_ACTIVATED, invite.grantType(), invite.inviteId(),
            account.userId(), account.userId(), now);
        log.info("event=delegation_activated type={}", invite.grantType());
        return new Activated(invite.grantType(), verifiedUntil);
    }

    /** 이 로그인 하나의 MFA 확인. 토큰을 갱신해도 이어지고 다른 로그인에는 영향이 없다. */
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = DelegationException.class)
    public Verified challenge(Authentication authentication, String code) {
        PrincipalDetails login = requireKnownLogin(authentication);
        String userId = lockAccount(login).userId();
        if (access.liveGrants(userId).isEmpty()) {
            throw DelegationException.delegationRequired();
        }
        Instant now = now();
        Instant verifiedUntil = verify(login, code, now);
        store.audit(DelegationAction.MFA_VERIFIED, null, null, userId, userId, now);
        return new Verified(verifiedUntil);
    }

    /** 부르기 전에 사용자 행을 잠가야 한다. 그래야 같은 코드를 동시에 두 번 쓰거나 실패 횟수를 건너뛸 수 없다. */
    private Instant verify(PrincipalDetails login, String code, Instant now) {
        String userId = login.getUser().getUserId();
        Mfa mfa = store.findMfa(userId).orElseThrow(DelegationException::notEnrolled);
        if (mfa.lockedUntil() != null && now.isBefore(mfa.lockedUntil())) {
            throw DelegationException.locked(Duration.between(now, mfa.lockedUntil()));
        }
        byte[] secret = secrets.open(userId, mfa.sealedSecret()).orElseThrow(DelegationException::notEnrolled);

        OptionalLong step = DelegationTotp.verify(secret, code, now, mfa.lastStep());
        if (step.isEmpty()) {
            int failures = mfa.failedAttempts() + 1;
            if (failures < MAX_FAILURES) {
                store.recordMfaFailure(userId, failures, null);
                throw DelegationException.codeInvalid();
            }
            store.recordMfaFailure(userId, 0, now.plus(LOCKED_FOR));
            store.audit(DelegationAction.MFA_LOCKED, null, null, userId, userId, now);
            log.warn("event=delegation_mfa_locked");
            throw DelegationException.locked(LOCKED_FOR);
        }
        store.recordMfaSuccess(userId, login.getLoginKey(), step.getAsLong(), now);
        return now.plus(DelegationAccess.MFA_VALID_FOR);
    }

    /** 부르기 전에 사용자 행을 잠가야 한다. 그래야 확인한 이메일 로그인이 그 사이 해제되거나 옮겨지지 않는다. */
    private Invite lockInvite(String token, String userId) {
        Invite invite = store.lockInvite(DelegationSecrets.hash(token)).orElseThrow(DelegationException::inviteInvalid);
        requireUsable(invite);
        if (!sentTo(invite, userId)) {
            throw DelegationException.emailMismatch();
        }
        // 가입에 쓴 초대는 그때 만든 계정의 것이다. 그 계정이 지워졌으면 아무도 쓸 수 없다.
        if (invite.signedUpAt() != null && !userId.equals(invite.signupUserId())) {
            throw DelegationException.inviteInvalid();
        }
        return invite;
    }

    private void requireUsable(Invite invite) {
        if (!fromActiveOwner(invite)) {
            throw DelegationException.inviteInvalid();
        }
        if (expired(invite)) {
            throw DelegationException.inviteExpired();
        }
    }

    /** 초대한 사람이 지금도 소유자여야 한다. */
    private boolean fromActiveOwner(Invite invite) {
        return access.activeOwnerId().filter(invite.invitedBy()::equals).isPresent();
    }

    private static boolean expired(Invite invite) {
        return !Instant.now().isBefore(invite.expiresAt());
    }

    /** 이 계정에 지금 연결된 이메일 로그인이 초대에 지정한 바로 그 주소인지. */
    private boolean sentTo(Invite invite, String userId) {
        return logins.findSocials(userId).stream()
            .filter(login -> OwnerLinkService.EMAIL.equals(login.provider()))
            .anyMatch(login -> invite.emailMac().equals(secrets.emailMac(login.subject())));
    }

    private static PrincipalDetails requireKnownLogin(Authentication authentication) {
        PrincipalDetails login = DelegationAccess.login(authentication).orElseThrow(AccountAccessException::denied);
        DelegationAccess.loginKey(login).orElseThrow(DelegationException::reauthRequired);
        return login;
    }

    /** 잠금을 기다리는 동안 정지되거나 역할이 바뀌었으면 이 로그인은 이미 끝난 것이다. */
    private AccountSnapshot lockAccount(PrincipalDetails login) {
        return PtSessionLocks.acquire(() -> accounts.lock(login.getUser().getUserId()))
            .filter(account -> account.active() && login.getTokenEpoch() >= account.minTokenEpoch())
            .orElseThrow(AccountAccessException::denied);
    }

    /** 인증 앱의 목록에 보이는 이름에는 가린 이메일만 넣는다. */
    private static String otpauthUri(String maskedEmail, String secret) {
        String label = URLEncoder.encode(ISSUER + ":" + maskedEmail, StandardCharsets.UTF_8)
            .replace("+", "%20");
        return "otpauth://totp/" + label + "?secret=" + secret + "&issuer=" + ISSUER
            + "&algorithm=SHA1&digits=6&period=" + DelegationTotp.STEP_SECONDS;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
