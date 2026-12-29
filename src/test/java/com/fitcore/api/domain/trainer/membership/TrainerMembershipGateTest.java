package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.exception.BusinessException;

/** fit.trainer.enabled 를 일부러 지정하지 않는다. 기본값이 꺼짐이어야 한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerMembershipGateTest {
    private static final String BASE = "/api/trainer/members";
    private static final String RELATIONSHIPS = "/api/trainer/relationships";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 28, 0, 0);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerAccess trainerAccess;
    @Autowired
    private TrainerLinkRepository linkRepository;
    @Autowired
    private MembershipStore store;
    @Autowired
    private com.fitcore.api.domain.trainer.privacy.PrivacyConsentService privacy;
    @Autowired
    private TrainerMemberships memberships;

    @Test
    void endpointsDoNotExistByDefaultAndStillRequireLogin() throws Exception {
        String token = "Bearer " + tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(user("TRAINER")).orElseThrow()), null, List.of()), null);

        for (String path : List.of(BASE, BASE + "/capacity", BASE + "/applications", RELATIONSHIPS)) {
            mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
            mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, token)).andExpect(status().isNotFound());
        }
        for (String path : List.of(BASE + "/code", BASE + "/applications", BASE + "/x/approve", BASE + "/x/reject",
            RELATIONSHIPS + "/x/pause", RELATIONSHIPS + "/x/resume", RELATIONSHIPS + "/x/end", RELATIONSHIPS + "/transfers")) {
            mockMvc.perform(post(path)).andExpect(status().isUnauthorized());
            mockMvc.perform(post(path).header(JwtFilter.AUTHORIZATION_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"x\"}")).andExpect(status().isNotFound());
        }
    }

    @Test
    void storedApprovalsAreInertWhileTheFeatureIsOff() {
        String trainer = user("TRAINER");
        String member = user("MEMBER");
        var service = com.fitcore.api.domain.trainer.privacy.ConsentPurpose.SERVICE;
        privacy.grant(member, service, service.version());
        String linkId = linkRepository.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(trainer).memberId(member).trainerEpoch(1).memberEpoch(1).createdAt(NOW).build()).getId();
        String applicationId = UUID.randomUUID().toString();
        store.insertPending(applicationId, trainer, member, 1, 1, MembershipCodes.hash(applicationId), NOW);
        store.activate(applicationId, linkId, NOW);

        // 기능이 켜져 있었다면 유효한 승인이다.
        TrainerMemberships enabled = new TrainerMemberships(store, trainerAccess, transactionManager, true);
        assertThat(enabled.approved(linkId)).isTrue();
        assertThat(enabled.requireApprovedLink(trainer, member)).isEqualTo(linkId);

        assertThat(memberships.approved(linkId)).isFalse();
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        assertThatThrownBy(() -> memberships.requireApprovedLink(trainer, member)).isInstanceOf(BusinessException.class);
        // 관리자가 확인하는 현원은 꺼져 있어도 실제 값이다.
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(null, 1, 0));
        assertThatThrownBy(() -> memberships.setCapacity(trainer, trainer, 5)).isInstanceOf(AccountAccessException.class);
    }

    private String user(String role) {
        String userId = users.saveAndFlush(
            UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = 1 WHERE user_id = ?", role, userId);
        return userId;
    }
}
