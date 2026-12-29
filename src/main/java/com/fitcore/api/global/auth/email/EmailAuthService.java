package com.fitcore.api.global.auth.email;

import java.util.Map;
import java.util.function.Supplier;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.account.DelegationService;
import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.email.EmailChallengeStore.Issued;
import com.fitcore.api.global.auth.email.EmailChallengeStore.Purpose;
import com.fitcore.api.global.auth.email.EmailCredentialStore.EmailLogin;
import com.fitcore.api.global.auth.invitation.SignupInvitations;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.auth.proof.LoginProofStore;

/**
 * 이메일 가입, 로그인, 비밀번호 재설정과 이메일 로그인 연결. 계약은 CONTRACT29.md 에 있다.
 *
 * <p>비밀번호는 메일함을 확인한 사람만 정한다. 남의 주소로 먼저 가입해 두고 주인이 확인해 주기를 기다릴 수 없다.
 * 로그인하면 소셜 로그인과 같은 일회용 코드를 주므로 세션은 기존 교환 API 로만 만든다.
 */
@Service
class EmailAuthService {
    private final EmailChallengeStore challenges;
    private final EmailCredentialStore credentials;
    private final EmailPasswords passwords;
    private final EmailNotifier notifier;
    private final EmailAuthLimiter limiter;
    private final SignupInvitations invitations;
    private final DelegationService delegation;
    private final OwnerLinkService links;
    private final UserRepository users;
    private final TokenProvider tokens;
    private final LoginProofStore loginProofs;
    private final TransactionTemplate transaction;

    EmailAuthService(EmailChallengeStore challenges, EmailCredentialStore credentials, EmailPasswords passwords,
        EmailNotifier notifier, EmailAuthLimiter limiter, SignupInvitations invitations, DelegationService delegation,
        OwnerLinkService links, UserRepository users, TokenProvider tokens, LoginProofStore loginProofs,
        PlatformTransactionManager transactionManager) {
        this.challenges = challenges;
        this.credentials = credentials;
        this.passwords = passwords;
        this.notifier = notifier;
        this.limiter = limiter;
        this.invitations = invitations;
        this.delegation = delegation;
        this.links = links;
        this.users = users;
        this.tokens = tokens;
        this.loginProofs = loginProofs;
        // MariaDB 의 기본 REPEATABLE READ 에서는 잠금을 기다린 뒤에도 예전 값을 읽을 수 있다.
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** @return challengeId. 이미 가입된 주소여도 답은 같고 메일 내용만 다르다. */
    String startSignup(String rawEmail, String client) {
        String email = EmailAddress.require(rawEmail);
        invitations.requireAvailable();
        notifier.requireAvailable();
        limiter.mail(Purpose.SIGNUP, email, client);
        boolean registered = registered(email);
        Issued issued = challenges.issue(Purpose.SIGNUP, email);
        if (registered) {
            notifier.existingAccount(email);
        } else {
            notifier.code(Purpose.SIGNUP, email, issued.code());
        }
        return issued.challengeId();
    }

    /**
     * 사용자, 이메일 로그인, 초대 사용을 한 트랜잭션에서 저장한다. 하나라도 안 되면 모두 되돌리고 확인 코드도 남는다.
     *
     * <p>운영자·연구자 초대(V41)의 토큰은 여기서만 초대로 받는다. 방금 확인한 이 주소로 온 초대여야 하고, 가입만 될 뿐 권한은
     * 생기지 않는다. 그 초대가 아니면 이유를 알리지 않고 일반 초대로 확인하므로, 쓸 수 없는 토큰은 모르는 코드와 똑같이 거절된다.
     */
    String completeSignup(
        String challengeId, String code, String password, String invitationCode, String name, String client) {
        limiter.activation(client);
        String invitation = SignupInvitations.normalize(invitationCode);
        String email = challenges.attempt(Purpose.SIGNUP, challengeId, code)
            .orElseThrow(EmailAuthException::codeInvalid);
        passwords.requireAcceptable(password, email);
        String hash = passwords.hash(password);

        EmailLogin created = write(() -> {
            challenges.take(Purpose.SIGNUP, challengeId, email).orElseThrow(EmailAuthException::codeInvalid);
            if (registered(email)) {
                throw EmailAuthException.alreadyRegistered();
            }
            UserProfileEntity user = UserProfileEntity.builder()
                .email(email).name(name).status(UserStatus.ACTIVE).build();
            user.setCreatedIp(client);
            user.setUpdatedIp(client);
            String userId = users.saveAndFlush(user).getUserId();
            EmailLogin login = credentials.create(userId, email, hash);
            if (!delegation.claimAtSignup(invitation, userId)) {
                invitations.claim(invitation, userId);
            }
            return login;
        });
        return loginCode(created);
    }

    String login(String rawEmail, String password, String client) {
        String email = EmailAddress.require(rawEmail);
        limiter.login(email, client);
        EmailLogin login = credentials.find(email).orElse(null);
        String hash = login == null ? null : credentials.passwordHash(login).orElse(null);
        if (!passwords.matches(password, hash)) {
            throw EmailAuthException.loginFailed();
        }
        String loginCode = loginCode(login);
        limiter.loggedIn(email, client);
        return loginCode;
    }

    /** @return challengeId. 이메일 로그인이 없어도 답은 같다. */
    String startReset(String rawEmail, String client) {
        String email = EmailAddress.require(rawEmail);
        notifier.requireAvailable();
        limiter.mail(Purpose.RESET, email, client);
        boolean hasLogin = credentials.find(email).isPresent();
        boolean hasAccount = users.findByEmail(email).isPresent();
        Issued issued = challenges.issue(Purpose.RESET, email);
        if (hasLogin) {
            notifier.code(Purpose.RESET, email, issued.code());
        } else if (hasAccount) {
            notifier.existingAccount(email);
        } else {
            notifier.nothing();
        }
        return issued.challengeId();
    }

    /** 이 이메일 로그인으로 열린 세션은 모두 끝난다. 함께 연결된 소셜 로그인의 세션은 그대로다. */
    void reset(String challengeId, String code, String password, String client) {
        limiter.activation(client);
        String email = challenges.attempt(Purpose.RESET, challengeId, code)
            .orElseThrow(EmailAuthException::codeInvalid);
        passwords.requireAcceptable(password, email);
        String hash = passwords.hash(password);
        write(() -> {
            challenges.take(Purpose.RESET, challengeId, email).orElseThrow(EmailAuthException::codeInvalid);
            credentials.replacePassword(
                credentials.lock(email).orElseThrow(EmailAuthException::codeInvalid), hash);
            return null;
        });
        limiter.loggedIn(email, client);
        notifyPasswordChanged(email);
    }

    /** 연결할 메일함에 코드를 보낸다. 다른 계정이 쓰는 주소인지는 코드를 확인한 다음에만 알 수 있다. */
    String startLink(Authentication authentication, String rawEmail, String client) {
        OwnerLinkService.Requester requester = links.requireEmailLinkable(authentication);
        String email = EmailAddress.require(rawEmail);
        notifier.requireAvailable();
        limiter.mail(Purpose.LINK, email, client);
        Issued issued = challenges.issue(Purpose.LINK, email, requester.socialAccountId(), requester.epoch());
        notifier.code(Purpose.LINK, email, issued.code());
        return issued.challengeId();
    }

    /**
     * 방금 한 로그인과 방금 확인한 메일함, 두 가지가 모두 있어야 연결한다. 이미 있던 이메일 로그인을 옮겨 오면 예전 비밀번호와
     * 세션은 끝난다. 기록은 어느 계정에서도 옮기거나 합치지 않는다.
     */
    void confirmLink(Authentication authentication, String challengeId, String code, String password) {
        OwnerLinkService.Requester requester = links.requireEmailLinkable(authentication);
        String email = challenges.attempt(Purpose.LINK, challengeId, code)
            .orElseThrow(EmailAuthException::codeInvalid);
        passwords.requireAcceptable(password, email);
        String hash = passwords.hash(password);
        write(() -> {
            EmailChallengeStore.Challenge challenge = challenges.take(Purpose.LINK, challengeId, email)
                .filter(each -> requester.socialAccountId().equals(each.socialAccountId()))
                .orElseThrow(EmailAuthException::codeInvalid);
            links.linkVerifiedEmail(authentication, email, challenge.accessEpoch());
            credentials.replacePassword(credentials.lock(email).orElseThrow(EmailAuthException::busy), hash);
            return null;
        });
    }

    private boolean registered(String email) {
        return credentials.find(email).isPresent() || users.findByEmail(email).isPresent();
    }

    private <T> T write(Supplier<T> work) {
        try {
            return transaction.execute(status -> work.get());
        } catch (DataIntegrityViolationException e) {
            // 확인하는 사이에 같은 주소가 먼저 등록됐다. 다시 부르면 이유를 알 수 있다.
            throw EmailAuthException.busy();
        }
    }

    /** 활성 계정의 로그인만 토큰으로 만든다. 토큰은 서버에 두고, 한 번만 쓰는 코드를 준다. */
    private String loginCode(EmailLogin login) {
        UserProfileEntity user = users.findById(login.userId())
            .filter(found -> found.getStatus() == UserStatus.ACTIVE && found.getSandboxOwnerId() == null)
            .orElseThrow(EmailAuthException::loginFailed);
        PrincipalDetails principal = new PrincipalDetails(user, Map.of(), login.socialAccountId());
        return loginProofs.issue(tokens.createToken(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()),
            user.getProfileImageUrl()));
    }

    /** 비밀번호는 이미 바뀌었으므로 안내 메일을 보내지 못해도 성공이다. */
    private void notifyPasswordChanged(String email) {
        try {
            notifier.passwordChanged(email);
        } catch (EmailAuthException e) {
            // EmailNotifier 가 기록했다.
        }
    }
}
