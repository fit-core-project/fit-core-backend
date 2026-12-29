package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 소유자 설정이 꺼지면 예전 소유자도, 정상적으로 위임받은 관리자도 모두 막힌다. */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=false",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + DelegatedAdminOwnerOffTest.OWNER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DelegatedAdminOwnerOffTest {
    static final String OWNER_SUBJECT = "synthetic-owner-off";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private TrainerAccess trainerAccess;

    @Test
    void nobodyIsAdminWithoutAConfiguredOwner() throws Exception {
        String ownerSocial = UUID.randomUUID().toString();
        UserProfileEntity owner = newAdmin(ownerSocial, OWNER_SUBJECT);
        String delegateSocial = UUID.randomUUID().toString();
        UserProfileEntity delegate = newAdmin(delegateSocial, "k-" + UUID.randomUUID());
        jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, access_epoch,"
                + " created_at) VALUES (?, ?, 'ADMIN_GRANTED', 1, ?)",
            owner.getUserId(), delegate.getUserId(), LocalDateTime.now());

        assertThat(adminStatus(owner, ownerSocial)).isEqualTo(403);
        assertThat(adminStatus(delegate, delegateSocial)).isEqualTo(403);
        assertThat(trainerAccess.masterUserId()).isEmpty();
        assertThat(trainerAccess.activeOwner(null)).isFalse();
        assertThat(trainerAccess.activeAdmin(null)).isFalse();
    }

    private UserProfileEntity newAdmin(String socialAccountId, String subject) {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, user.getUserId(), subject);
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN', access_epoch = 1, min_token_epoch = 1"
            + " WHERE user_id = ?", user.getUserId());
        return userRepository.findById(user.getUserId()).orElseThrow();
    }

    private int adminStatus(UserProfileEntity user, String socialAccountId) throws Exception {
        String token = tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), socialAccountId), null, List.of()), null);
        return mockMvc.perform(get("/api/admin/audit-logs").header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse().getStatus();
    }
}
