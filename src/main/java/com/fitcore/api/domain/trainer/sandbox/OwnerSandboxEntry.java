package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Optional;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Service;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.SandboxTokens;

/**
 * 소유자가 헤더 없이 합성 계정 하나로 완전히 전환하는 입구. 짧은 토큰을 주고, 그 토큰의 요청마다 처음부터 다시 확인한다.
 *
 * <p>서버에 남는 것이 없다. 토큰을 버리면 나간 것이고, 소유자의 로그인이 끝나거나 샌드박스를 초기화하면 바로 쓸 수 없다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OwnerSandboxEntry {
    private final OwnerSandboxService sandbox;
    private final SandboxTokens tokens;

    /** @param userId 합성 계정의 ID. 소유자의 값은 하나도 담지 않는다. */
    public record Entered(String accessToken, SandboxPersona persona, String userId, Instant expiresAt) {
    }

    /**
     * 이미 만들어 둔 합성 계정으로만 들어간다. 여기서 만들지는 않는다.
     *
     * @param ownerToken login 을 인증한 토큰
     */
    public Entered enter(Authentication login, String ownerToken, SandboxPersona persona) {
        UserProfileEntity account = sandbox.principal(sandbox.requireOwner(login), persona).getUser();
        SandboxTokens.Issued issued;
        try {
            issued = tokens.issue(ownerToken, account);
        } catch (AuthenticationException e) {
            throw SandboxException.tokenInvalid();
        }
        log.info("event=owner_sandbox_entered persona={}", persona);
        return new Entered(issued.value(), persona, account.getUserId(), issued.expiresAt());
    }

    /**
     * 소유자의 로그인, 지금도 소유자인지, 토큰의 계정이 아직 그 소유자의 같은 합성 계정이고 초기화되지 않았는지를 확인한다.
     * 무엇이 맞지 않는지는 알리지 않는다.
     *
     * <p>로그인하지 않은 요청의 아무 값이나 들어온다. 서명이 틀린 값에 DB 연결을 쓰지 않도록 트랜잭션으로 묶지 않는다.
     *
     * @return 샌드박스 토큰이 아니면 비어 있다.
     */
    public Optional<SandboxPrincipal> resume(String token) {
        try {
            return tokens.open(token).map(this::requirePersona);
        } catch (AuthenticationException | SandboxException e) {
            throw SandboxException.tokenInvalid();
        }
    }

    private SandboxPrincipal requirePersona(SandboxTokens.Opened token) {
        SandboxPrincipal principal = sandbox.principal(sandbox.requireOwner(token.owner()), token.persona());
        UserProfileEntity account = principal.getUser();
        if (!account.getUserId().equals(token.userId()) || account.getAccessEpoch() != token.epoch()
            || account.getStatus() != UserStatus.ACTIVE) {
            throw SandboxException.tokenInvalid();
        }
        return principal;
    }
}
