package com.fitcore.api.global.auth.jwt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.user.repository.UserRepository;

@ExtendWith(MockitoExtension.class)
class JwtFilterTest {
    @Mock
    private TokenProvider tokenProvider;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /** 데모 로그인은 없어졌다. 예전 데모 토큰은 서명이 없는 토큰일 뿐이며 사용자를 조회하지도 않는다. */
    @Test
    void demoAndMalformedTokensNeverAuthenticate() throws Exception {
        UserRepository users = mock(UserRepository.class);
        TokenProvider realProvider = new TokenProvider(
            "synthetic-filter-secret-for-hs512-that-is-long-enough-2026-padding-padding", 3600,
            users, mock(TrainerAccess.class));
        realProvider.init();
        JwtFilter filter = new JwtFilter(realProvider);

        for (String token : List.of(demoToken(), demoToken().replaceAll("demo$", ""), "e30.e30.demo", "e30.%%.demo",
            "a.b.c", "..", "demo", JwtFilter.DEMO_USER_ID)) {
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(requestWithBearer(token), new MockHttpServletResponse(), chain);

            assertThat(SecurityContextHolder.getContext().getAuthentication()).as(token).isNull();
            assertThat(chain.getRequest()).as("익명으로 이어져 경로 규칙이 401 을 준다: " + token).isNotNull();
        }
        verifyNoInteractions(users);
    }

    @Test
    void normalJwtAuthenticationUsesTokenProvider() throws Exception {
        String jwt = "normal.jwt.token";
        var authentication = new UsernamePasswordAuthenticationToken(
            "user-001",
            jwt,
            List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        when(tokenProvider.validateToken(jwt)).thenReturn(true);
        when(tokenProvider.getAuthentication(jwt)).thenReturn(authentication);

        JwtFilter filter = new JwtFilter(tokenProvider);
        MockHttpServletRequest request = requestWithBearer(jwt);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(authentication);
        verify(tokenProvider).validateToken(jwt);
        verify(tokenProvider).getAuthentication(jwt);
    }

    @Test
    void validJwtOfWithdrawnUserIsRejectedWith401AndChainStops() throws Exception {
        String jwt = "withdrawn.jwt.token";
        when(tokenProvider.validateToken(jwt)).thenReturn(true);
        when(tokenProvider.getAuthentication(jwt)).thenThrow(new UsernameNotFoundException("gone"));

        JwtFilter filter = new JwtFilter(tokenProvider);
        MockHttpServletRequest request = requestWithBearer(jwt);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":\"U003\"");
        assertThat(chain.getRequest()).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private MockHttpServletRequest requestWithBearer(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
        return request;
    }

    private static String demoToken() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString(mapper.writeValueAsBytes(Map.of("alg", "none", "typ", "JWT")));
        String payload = encoder.encodeToString(
            mapper.writeValueAsString(Map.of(
                "sub", "interviewer.demo@fit-core.local",
                "auth", "ROLE_ADMIN",
                "profileImage", "",
                "iat", 1,
                "exp", 4_102_444_800L,
                "demo", true
            )).getBytes(StandardCharsets.UTF_8)
        );
        return header + "." + payload + ".demo";
    }
}
