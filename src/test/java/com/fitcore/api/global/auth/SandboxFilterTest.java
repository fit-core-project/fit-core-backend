package com.fitcore.api.global.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.DispatcherType;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxService;
import com.fitcore.api.domain.trainer.sandbox.SandboxException;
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

    /** Every weight endpoint of the contract, as each persona. The handler must only ever see the synthetic account. */
    @ParameterizedTest
    @CsvSource({
        "GET, equipment", "POST, equipment", "PUT, equipment/e1", "POST, equipment/e1/select", "DELETE, equipment/e1",
        "GET, members/m1/equipment", "GET, sharing", "PUT, sharing", "GET, prescriptions",
        "GET, members/m1/prescriptions", "PUT, members/m1/prescriptions/47", "DELETE, members/m1/prescriptions/47",
        "GET, members/m1/feedback", "GET, analytics-consent", "PUT, analytics-consent", "GET, analytics",
        "POST, feedback", "GET, feedback", "POST, recommend"
    })
    void weightRoutesRunAsTheChosenPersonaAndNeverAsTheOwner(String method, String path) throws Exception {
        for (SandboxPersona key : SandboxPersona.values()) {
            when(sandbox.requireOwner(any())).thenReturn("owner");
            when(sandbox.principal("owner", key)).thenReturn(persona(key.name()));

            Outcome outcome = send(method, "/api/weight/" + path, key.name());

            assertThat(outcome.user()).as(key.name()).isEqualTo(key.name());
            assertThat(outcome.response().getHeader(SandboxFilter.HEADER)).isEqualTo(key.name());
        }
    }

    /** Opening one prefix must not open its neighbours or an administration route with the same word in it. */
    @ParameterizedTest
    @ValueSource(strings = {"/api/weights", "/api/weight-admin/equipment", "/api/weightless", "/api/Weight/equipment",
        "/api/admin/weight/equipment", "/api/v1/weight/equipment", "/api/dev/weight/equipment", "/weight/equipment"})
    void routesThatOnlyLookLikeWeightStayClosed(String path) throws Exception {
        when(sandbox.requireOwner(any())).thenReturn("owner");
        when(sandbox.principal(anyString(), any())).thenReturn(persona("member"));

        expectRefused(send("GET", path, SandboxPersona.MEMBER_1.name()), 403, "SANDBOX_ROUTE_BLOCKED");

        verify(sandbox, never()).principal(anyString(), any());
    }

    @Test
    void aWeightRequestThatCannotBeAPersonaIsRefusedInsteadOfRunningAsTheCaller() throws Exception {
        String path = "/api/weight/equipment";
        when(sandbox.requireOwner(any())).thenThrow(SandboxException.ownerOnly());
        expectRefused(send("POST", path, SandboxPersona.MEMBER_1.name()), 403, "SANDBOX_OWNER_ONLY");

        SandboxFilterTest owned = new SandboxFilterTest();
        when(owned.sandbox.requireOwner(any())).thenReturn("owner");
        for (String value : new String[] {"", "member_1", "MEMBER_0", "MEMBER_11", "TRAINER,MEMBER_1", "OWNER", UUID.randomUUID().toString()}) {
            expectRefused(owned.send("POST", path, value), 400, "SANDBOX_HEADER_INVALID");
        }
        expectRefused(owned.send("POST", path, "MEMBER_1", "MEMBER_2"), 400, "SANDBOX_HEADER_INVALID");
        verify(owned.sandbox, never()).principal(anyString(), any());
    }

    /** Without the header nothing about a normal weight request changes, and without a login no persona is looked up. */
    @Test
    void theWeightRouteGrantsNothingOutsideTheSandbox() throws Exception {
        assertThat(send("GET", "/api/weight/equipment").user()).isEqualTo("caller");

        SecurityContextHolder.clearContext();
        var request = new MockHttpServletRequest("GET", "/api/weight/equipment");
        request.addHeader(SandboxFilter.HEADER, SandboxPersona.MEMBER_1.name());
        var seen = new AtomicReference<String>();
        filter.doFilter(request, new MockHttpServletResponse(),
            (req, res) -> seen.set("login=" + SecurityContextHolder.getContext().getAuthentication()));

        assertThat(seen.get()).isEqualTo("login=null");
        verify(sandbox, never()).requireOwner(any());
        verify(sandbox, never()).principal(anyString(), any());
    }

    @Test
    void onlyTheVerifiedOwnerAndTheirVerifiedPersonasHaveNoPerMinuteLimit() throws Exception {
        TrainerAccess access = mock(TrainerAccess.class);
        var limiter = new AiRequestLimiter(2, 20, 20, 100, access);
        var owner = new PrincipalDetails(user("owner"), null, "verified-login");
        when(access.activeOwner(argThat(login -> login != null && login.getPrincipal() == owner))).thenReturn(true);
        when(access.ownSandboxTrainer("trainer")).thenReturn(true);
        when(access.ownSandboxMember("member")).thenReturn(true);

        for (PrincipalDetails caller : new PrincipalDetails[] {persona("former-trainer"), persona("former-member"),
            new PrincipalDetails(user("someone-else")), new PrincipalDetails(user("owner"))}) {
            assertThat(allowed(limiter, caller)).isTrue();
            assertThat(allowed(limiter, caller)).isTrue();
            assertThat(allowed(limiter, caller)).as("The third call of %s", caller.getUsername()).isFalse();
        }
        for (int call = 0; call < 4; call++) {
            for (PrincipalDetails unlimited : new PrincipalDetails[] {owner, persona("trainer"), persona("member")}) {
                assertThat(allowed(limiter, unlimited)).isTrue();
            }
        }
        // 8 + 12 calls: the global limit of 20 stops the owner and the personas as well.
        for (PrincipalDetails caller : new PrincipalDetails[] {owner, persona("trainer"), persona("member"),
            persona("member-2")}) {
            assertThat(allowed(limiter, caller)).isFalse();
        }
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

    /** @param user who the rest of the chain saw, or null when the filter stopped the request */
    private record Outcome(String user, MockHttpServletResponse response) {
    }

    private Outcome send(String method, String path, String... header) throws Exception {
        signIn(new PrincipalDetails(user("caller")));
        var request = new MockHttpServletRequest(method, path);
        for (String value : header) {
            request.addHeader(SandboxFilter.HEADER, value);
        }
        var response = new MockHttpServletResponse();
        var seen = new AtomicReference<String>();
        filter.doFilter(request, response, (req, res) -> seen.set(
            ((PrincipalDetails) SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                .getUser().getUserId()));
        return new Outcome(seen.get(), response);
    }

    private static void expectRefused(Outcome outcome, int status, String code) throws Exception {
        assertThat(outcome.user()).as("The request must stop at the filter").isNull();
        assertThat(outcome.response().getStatus()).isEqualTo(status);
        assertThat(outcome.response().getContentAsString()).contains("\"" + code + "\"");
        assertThat(outcome.response().getHeader(SandboxFilter.HEADER)).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).as("No login is left behind").isNull();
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
