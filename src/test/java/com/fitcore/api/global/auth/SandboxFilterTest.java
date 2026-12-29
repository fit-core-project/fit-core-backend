package com.fitcore.api.global.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.DispatcherType;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxService;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.infrastructure.ai.AiRequestLimiter;

class SandboxFilterTest {
    private final OwnerSandboxService sandbox = mock(OwnerSandboxService.class);
    private final SandboxFilter filter = new SandboxFilter(sandbox);

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** JwtFilter 는 비동기 재디스패치에서 소유자 로그인을 다시 넣는다. 그 뒤에도 합성 계정이어야 한다. */
    @Test
    void anAsyncRedispatchActsAsThePersonaToo() throws Exception {
        when(sandbox.requireOwner(any())).thenReturn("owner");
        when(sandbox.principal(anyString(), any())).thenReturn(persona("member"));
        for (DispatcherType type : new DispatcherType[] {DispatcherType.REQUEST, DispatcherType.ASYNC}) {
            signIn(new PrincipalDetails(user("owner")));
            var request = new MockHttpServletRequest("GET", "/api/profile/me");
            request.setDispatcherType(type);
            request.addHeader(SandboxFilter.HEADER, SandboxPersona.MEMBER_1.name());
            var seen = new AtomicReference<String>();

            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> seen.set(
                ((PrincipalDetails) SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                    .getUser().getUserId()));

            assertThat(seen.get()).as(type.name()).isEqualTo("member");
        }
    }

    @Test
    void everyPersonaHasItsOwnPerMinuteLimitAndOnlyTheVerifiedOwnerHasNone() throws Exception {
        TrainerAccess access = mock(TrainerAccess.class);
        var limiter = new AiRequestLimiter(2, 20, 12, 100, access);
        var owner = new PrincipalDetails(user("owner"), null, "verified-login");
        when(access.activeOwner(argThat(login -> login != null && login.getPrincipal() == owner))).thenReturn(true);

        for (PrincipalDetails caller : new PrincipalDetails[] {persona("trainer"), persona("member"),
            new PrincipalDetails(user("someone-else")), new PrincipalDetails(user("owner"))}) {
            assertThat(allowed(limiter, caller)).isTrue();
            assertThat(allowed(limiter, caller)).isTrue();
            assertThat(allowed(limiter, caller)).as("The third call of %s", caller.getUsername()).isFalse();
        }
        for (int call = 0; call < 4; call++) {
            assertThat(allowed(limiter, owner)).isTrue();
        }
        // 8 + 4 calls: the global limit of 12 stops the owner as well.
        assertThat(allowed(limiter, owner)).isFalse();
        assertThat(allowed(limiter, persona("member-2"))).isFalse();
    }

    @Test
    void outsideTheSandboxThePayerIsTheCaller() {
        assertThat(SandboxPrincipal.payer("anyone")).isEqualTo("anyone");
        signIn(new PrincipalDetails(user("owner")));
        assertThat(SandboxPrincipal.payer("owner")).isEqualTo("owner");
        assertThat(SandboxPrincipal.active()).isFalse();
        signIn(persona("member"));
        assertThat(SandboxPrincipal.payer("member")).isEqualTo("owner");
        assertThat(SandboxPrincipal.active()).isTrue();
    }

    private static boolean allowed(AiRequestLimiter limiter, PrincipalDetails caller) throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/ai/parse-diet");
        request.setUserPrincipal(signIn(caller));
        return limiter.preHandle(request, new MockHttpServletResponse(), new Object());
    }

    private static Authentication signIn(PrincipalDetails principal) {
        var login = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(login);
        return login;
    }

    private static SandboxPrincipal persona(String userId) {
        return new SandboxPrincipal(user(userId), "owner");
    }

    private static UserProfileEntity user(String userId) {
        UserProfileEntity user = UserProfileEntity.builder().email(userId + "@fitcore.test").build();
        ReflectionTestUtils.setField(user, "userId", userId);
        return user;
    }
}
