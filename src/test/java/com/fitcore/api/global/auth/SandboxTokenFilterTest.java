package com.fitcore.api.global.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.DispatcherType;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxEntry;
import com.fitcore.api.domain.trainer.sandbox.SandboxException;
import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;
import com.fitcore.api.domain.user.entity.UserProfileEntity;

/** 토큰의 내용은 acceptance 의 SandboxEnterTest 가 실제로 확인한다. 여기서는 필터가 누구로 넘기는지만 본다. */
class SandboxTokenFilterTest {
    private static final String TOKEN = "sandbox-token";

    private final OwnerSandboxEntry sandbox = mock(OwnerSandboxEntry.class);
    private final SandboxTokenFilter filter = new SandboxTokenFilter(sandbox);
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** JwtFilter 는 이 토큰을 모르므로 재디스패치마다 여기서 다시 로그인시켜야 한다. 오류 경로는 목록에 없어도 막지 않는다. */
    @ParameterizedTest
    @CsvSource({"REQUEST, /api/profile/me", "ASYNC, /api/profile/me", "ERROR, /error"})
    void everyDispatchActsAsThePersona(DispatcherType type, String path) throws Exception {
        accept();
        var request = request("GET", path);
        request.setDispatcherType(type);
        if (type == DispatcherType.ERROR) {
            request.setAttribute("jakarta.servlet.error.request_uri", "/api/profile/me");
        }
        assertThat(send(request)).isEqualTo("member");
        assertThat(response.getHeader(SandboxFilter.HEADER)).isEqualTo("MEMBER_1");
    }

    /** /error 를 직접 부르는 것은 오류 재디스패치가 아니다. */
    @Test
    void theErrorPageCannotBeRequestedDirectly() throws Exception {
        accept();
        assertThat(send(request("GET", "/error"))).isNull();
        expectRefused(403, "SANDBOX_ROUTE_BLOCKED");
    }

    @Test
    void theAiReadinessQuestionIsOpenOnlyToTheToken() throws Exception {
        accept();
        assertThat(send(request("GET", "/api/v1/ai/readiness"))).isEqualTo("member");
        assertThat(SandboxFilter.allows(request("GET", "/api/v1/ai/readiness"))).isFalse();
        SecurityContextHolder.clearContext();
        assertThat(send(request("POST", "/api/v1/ai/readiness"))).isNull();
    }

    @ParameterizedTest
    @EnumSource(DispatcherType.class)
    void anEndedTokenStopsHereOnEveryDispatchAndNeverContinuesAsAnyone(DispatcherType type) throws Exception {
        when(sandbox.resume(TOKEN)).thenThrow(invalid());
        var request = request("POST", "/api/v1/auth/session/logout");
        request.setDispatcherType(type);
        assertThat(send(request)).isNull();
        expectRefused(401, "SANDBOX_TOKEN_INVALID");
    }

    @Test
    void aTokenOfAnotherKindIsLeftToTheOrdinaryRules() throws Exception {
        when(sandbox.resume(anyString())).thenReturn(Optional.empty());
        assertThat(send(request("GET", "/api/profile/me"))).isEqualTo("nobody");
        assertThat(response.getHeader(SandboxFilter.HEADER)).isNull();
    }

    /** 이미 확인된 로그인이 있으면 토큰을 보지 않는다. 헤더로 고르는 방식은 SandboxFilter 의 몫이다. */
    @Test
    void anOrdinaryLoginIsNeverReplaced() throws Exception {
        var login = new PrincipalDetails(user("owner", null));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(login, null, login.getAuthorities()));
        var request = request("GET", "/api/profile/me");
        request.addHeader(SandboxFilter.HEADER, "MEMBER_1");
        assertThat(send(request)).isEqualTo("owner");
        verify(sandbox, never()).resume(anyString());
    }

    @Test
    void withoutABearerTokenNothingIsLookedUp() throws Exception {
        for (String authorization : new String[] {null, "", TOKEN, "Basic " + TOKEN, "bearer " + TOKEN}) {
            var request = new MockHttpServletRequest("GET", "/api/profile/me");
            if (authorization != null) {
                request.addHeader("Authorization", authorization);
            }
            assertThat(send(request)).isEqualTo("nobody");
        }
        verify(sandbox, never()).resume(anyString());
    }

    /** DB 장애를 로그인 끝남으로 알리면 화면이 나가 버린다. */
    @Test
    void aFailedLookupIsNotReportedAsAnEndedToken() {
        when(sandbox.resume(TOKEN)).thenThrow(new DataAccessResourceFailureException("down"));
        assertThatThrownBy(() -> send(request("GET", "/api/profile/me")))
            .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private void accept() {
        when(sandbox.resume(TOKEN)).thenReturn(
            Optional.of(new SandboxPrincipal(user("member", SandboxPersona.MEMBER_1), "owner")));
    }

    private static MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.addHeader("Authorization", "Bearer " + TOKEN);
        return request;
    }

    /** @return 뒤의 필터가 본 사용자. 로그인하지 않았으면 nobody, 이 필터에서 끝났으면 null */
    private String send(MockHttpServletRequest request) throws Exception {
        var seen = new AtomicReference<String>();
        filter.doFilter(request, response, (req, res) -> {
            var login = SecurityContextHolder.getContext().getAuthentication();
            seen.set(login == null ? "nobody" : ((PrincipalDetails) login.getPrincipal()).getUser().getUserId());
        });
        return seen.get();
    }

    private void expectRefused(int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getContentAsString()).contains("\"" + code + "\"");
        assertThat(response.getHeader(SandboxFilter.HEADER)).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private static SandboxException invalid() {
        return ReflectionTestUtils.invokeMethod(SandboxException.class, "tokenInvalid");
    }

    private static UserProfileEntity user(String userId, SandboxPersona persona) {
        UserProfileEntity user = UserProfileEntity.builder().email(userId + "@fitcore.test").build();
        ReflectionTestUtils.setField(user, "userId", userId);
        ReflectionTestUtils.setField(user, "sandboxPersona", persona);
        return user;
    }
}
