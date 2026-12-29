package com.fitcore.api.global.auth.jwt;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.assertj.core.api.Assertions.assertThat;
import com.fitcore.api.domain.user.enums.UserRole;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;

/**
 * 탈퇴(soft delete) 후에도 만료 전 JWT가 남아 있을 때, 보호된 엔드포인트가 401로 거부하는지 확인한다.
 * 실제 보안 필터 체인(addFilters 기본값 true)과 H2 test 프로필을 쓴다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WithdrawnUserTokenIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void withdrawnUsersStillValidTokenIsRejectedWith401OnProtectedWrite() throws Exception {
        String email = "withdraw-" + UUID.randomUUID() + "@fitcore.test";
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(email)
            .nickname("bye-" + UUID.randomUUID().toString().substring(0, 8))
            .status(UserStatus.ACTIVE)
            .build());
        String token = issueToken(user);

        // 탈퇴 전에는 같은 토큰으로 인증된다.
        mockMvc.perform(get("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andExpect(status().isOk());

        // 실제 탈퇴 API로 탈퇴한다.
        mockMvc.perform(delete("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andExpect(status().is2xxSuccessful());

        // 서명·만료가 유효한 같은 토큰으로 운동 기록 쓰기를 시도하면 401.
        mockMvc.perform(post("/api/workouts")
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("U003"));

        mockMvc.perform(get("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenOfWithdrawnAccountDoesNotAuthenticateNewAccountWithSameEmail() throws Exception {
        String email = "rejoin-" + UUID.randomUUID() + "@fitcore.test";
        UserProfileEntity original = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(email)
            .status(UserStatus.ACTIVE)
            .build());
        String oldToken = issueToken(original);

        mockMvc.perform(delete("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + oldToken))
            .andExpect(status().is2xxSuccessful());

        // 탈퇴 시 이메일이 익명화되므로 같은 소셜 이메일로 재가입할 수 있다.
        UserProfileEntity rejoined = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(email)
            .status(UserStatus.ACTIVE)
            .build());

        mockMvc.perform(get("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + oldToken))
            .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/profile/me")
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + issueToken(rejoined)))
            .andExpect(status().isOk());
    }

    @Test
    void oldAuthoritiesInTokenDoNotOverrideCurrentRole() throws Exception {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .status(UserStatus.ACTIVE)
            .build());
        String token = tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))), null);
        mockMvc.perform(get("/api/admin/exercises").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andExpect(status().isForbidden());
    }

    /** 이 테스트의 프로필에는 소유자 설정이 없다. 일반 계정은 그대로 쓰고 관리자 경로는 누구에게도 열리지 않는다. */
    @Test
    void withoutAMasterSettingAccountsWorkAndNobodyIsAdmin() throws Exception {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), UUID.randomUUID().toString());
        // 예전 관리자였던 계정
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN', account_role = 'ADMIN' WHERE user_id = ?",
            user.getUserId());
        PrincipalDetails login = new PrincipalDetails(
            userRepository.findById(user.getUserId()).orElseThrow(), Map.of(), socialAccountId);
        String bearer = "Bearer " + tokenProvider.createToken(
            new UsernamePasswordAuthenticationToken(login, null, login.getAuthorities()), null);

        mockMvc.perform(get("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, bearer))
            .andExpect(status().isOk());
        for (String path : List.of("/api/admin/exercises", "/api/admin/audit-logs", "/api/dev/logs")) {
            mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, bearer)).andExpect(status().isForbidden());
        }
    }

    @Test
    void suspendedAccountCannotContinueToUseAnIssuedToken() throws Exception {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.BANNED).build());
        mockMvc.perform(get("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + issueToken(user)))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void expiredSessionDoesNotRedirectApiRequestsToAnHtmlLogin() throws Exception {
        mockMvc.perform(get("/api/profile/me").accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void profileUpdatesCannotSelfApproveOrAssignRoles() throws Exception {
        var member = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        String bearer = "Bearer " + issueToken(member);
        mockMvc.perform(put("/api/profile/me").header(JwtFilter.AUTHORIZATION_HEADER, bearer)
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"nickname":"member","role":"ROLE_ADMIN","roles":["ROLE_MANAGER"],
                     "trainerStatus":"APPROVED","qualityConsent":true}
                    """))
            .andExpect(status().isOk());
        var saved = userRepository.findById(member.getUserId()).orElseThrow();
        assertThat(saved.getNickname()).isEqualTo("member");
        assertThat(saved.getRole()).isEqualTo(UserRole.ROLE_USER);
        mockMvc.perform(get("/api/admin/exercises").header(JwtFilter.AUTHORIZATION_HEADER, bearer))
            .andExpect(status().isForbidden());
    }

    private String issueToken(UserProfileEntity user) {
        var authentication = new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user),
            null,
            List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        return tokenProvider.createToken(authentication, null);
    }
}
