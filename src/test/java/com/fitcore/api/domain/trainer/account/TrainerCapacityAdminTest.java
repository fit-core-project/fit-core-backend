package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 승인·정원 API 의 입력 검사, 권한, 트랜잭션 경계. 정원 저장은 목으로 바꿔 이 모듈의 동작만 본다.
 * 실제 보안 필터 체인과 H2 를 쓰며 모든 식별자는 합성 값이다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=google",
    "app.trainer.master.subject=" + TrainerCapacityAdminTest.MASTER_SUBJECT,
    "app.trainer.applications-enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerCapacityAdminTest {
    static final String MASTER_SUBJECT = "synthetic-master-capacity-test";
    private static final List<String> INVALID_LIMITS = List.of(
        "null", "0", "-1", "10001", "99999999999", "10.5", "10.0", "1e2", "\"10\"", "true", "[10]");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private SocialAccountRepository socialAccountRepository;
    @Autowired
    private MasterBootstrapService masterBootstrapService;
    @Autowired
    private TrainerAccess trainerAccess;
    @MockitoBean
    private TrainerMemberships memberships;

    private Login master;
    private String masterToken;

    private record Login(String userId, String socialAccountId) {
    }

    @BeforeEach
    void signInMaster() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'google' AND provider_id = ?", MASTER_SUBJECT);
        master = newLogin("google", MASTER_SUBJECT);
        masterBootstrapService.onVerifiedLogin(
            socialAccountRepository.findById(master.socialAccountId()).orElseThrow());
        masterToken = token(master);
    }

    /** 소유자 관리자라도 정원 없이, 또는 잘못된 정원으로 승인할 수 없다. */
    @Test
    void approvalWithoutAValidCapacityChangesNothing() throws Exception {
        Login member = newMember();
        String approve = approvePath(member);
        long epoch = trainerAccess.epoch(member.userId());

        List<String> bodies = new ArrayList<>(List.of("{\"reasonCode\":\"OTHER\"}", "{\"maxMembers\":10}"));
        INVALID_LIMITS.forEach(limit -> bodies.add(approval(limit)));
        for (String body : bodies) {
            assertThat(send(post(approve), body, masterToken).andReturn().getResponse().getStatus())
                .as(body).isEqualTo(400);
        }

        assertUnapproved(member, epoch);
        verifyNoInteractions(memberships);
    }

    @Test
    void approvalSetsTheCapacityInTheSameTransactionAsTheRole() throws Exception {
        Login member = newMember();
        String approve = approvePath(member);
        List<String> seen = new ArrayList<>();
        doAnswer(call -> {
            seen.add(roleOf(member.userId()) + "/"
                + TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            return null;
        }).when(memberships).setCapacity(anyString(), anyString(), anyInt());

        send(post(approve), approval("25"), masterToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(true))
            .andExpect(jsonPath("$.role").value("TRAINER"));
        // 다시 승인해도 정원을 덮어쓰지 않는다.
        send(post(approve), approval("50"), masterToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(false));

        assertThat(seen).containsExactly("TRAINER/" + Connection.TRANSACTION_READ_COMMITTED);
        verify(memberships).setCapacity(master.userId(), member.userId(), 25);
        verifyNoMoreInteractions(memberships);
    }

    @Test
    void refusedCapacityRollsBackTheWholeApproval() throws Exception {
        Login member = newMember();
        String approve = approvePath(member);
        long epoch = trainerAccess.epoch(member.userId());
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT))
            .when(memberships).setCapacity(anyString(), anyString(), anyInt());

        send(post(approve), approval("10"), masterToken).andExpect(status().isConflict());

        assertUnapproved(member, epoch);
    }

    @Test
    void onlyTheMasterLoginCanReadOrChangeCapacity() throws Exception {
        Login trainer = newTrainer();
        Login member = newMember();
        Login legacyAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacyAdmin.userId());
        String path = capacityPath(trainer.userId());

        mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        mockMvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content(limit("5")))
            .andExpect(status().isUnauthorized());
        for (Login other : List.of(trainer, member, legacyAdmin)) {
            send(get(path), null, token(other)).andExpect(status().isForbidden());
            send(put(path), limit("5"), token(other)).andExpect(status().isForbidden());
        }
        verifyNoInteractions(memberships);
    }

    @Test
    void capacityIsReadAndChangedForAnActiveTrainer() throws Exception {
        Login trainer = newTrainer();
        String path = capacityPath(trainer.userId());

        when(memberships.capacity(trainer.userId())).thenReturn(new Capacity(null, 0, 0));
        send(get(path), null, masterToken)
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.maxMembers").value(nullValue()))
            .andExpect(jsonPath("$.remaining").value(0));

        // MariaDB 기본값(REPEATABLE READ)이면 잠금을 기다리기 전의 현원을 셀 수 있다.
        List<Integer> isolationLevels = new ArrayList<>();
        doAnswer(call -> {
            isolationLevels.add(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            return null;
        }).when(memberships).setCapacity(anyString(), anyString(), anyInt());
        when(memberships.capacity(trainer.userId())).thenReturn(new Capacity(10000, 3, 9997));
        for (int limit : List.of(1, 10000)) {
            send(put(path), limit(Integer.toString(limit)), masterToken)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.maxMembers").value(10000))
                .andExpect(jsonPath("$.activeCount").value(3))
                .andExpect(jsonPath("$.remaining").value(9997));
            verify(memberships).setCapacity(master.userId(), trainer.userId(), limit);
        }
        assertThat(isolationLevels)
            .containsExactly(Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_READ_COMMITTED);
    }

    @Test
    void invalidCapacityChangeIsRejected() throws Exception {
        Login trainer = newTrainer();
        List<String> bodies = new ArrayList<>(List.of("{}"));
        INVALID_LIMITS.forEach(limit -> bodies.add(limit(limit)));

        for (String body : bodies) {
            assertThat(send(put(capacityPath(trainer.userId())), body, masterToken)
                .andReturn().getResponse().getStatus()).as(body).isEqualTo(400);
        }
        verifyNoInteractions(memberships);
    }

    /** 정원 설정으로 회원을 승격하거나 본인·정지 계정에 정원을 줄 수 없다. */
    @Test
    void capacityChangeNeedsAnActiveTrainerAndNeverPromotes() throws Exception {
        Login member = newMember();
        send(put(capacityPath(member.userId())), limit("5"), masterToken)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        send(get(capacityPath(member.userId())), null, masterToken).andExpect(status().isConflict());
        assertThat(roleOf(member.userId())).isEqualTo("MEMBER");

        send(put(capacityPath(master.userId())), limit("5"), masterToken)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));
        String unknown = UUID.randomUUID().toString();
        send(put(capacityPath(unknown)), limit("5"), masterToken).andExpect(status().isNotFound());
        send(get(capacityPath(unknown)), null, masterToken).andExpect(status().isNotFound());
        verifyNoInteractions(memberships);

        Login suspended = newTrainer();
        send(post("/api/admin/accounts/" + suspended.userId() + "/suspend"),
            "{\"reasonCode\":\"OTHER\"}", masterToken).andExpect(status().isOk());
        send(put(capacityPath(suspended.userId())), limit("5"), masterToken)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        verifyNoInteractions(memberships);
        when(memberships.capacity(suspended.userId())).thenReturn(new Capacity(10, 0, 10));
        send(get(capacityPath(suspended.userId())), null, masterToken)
            .andExpect(status().isOk()).andExpect(jsonPath("$.maxMembers").value(10));
    }

    // ---------------------------------------------------------------- helpers

    private void assertUnapproved(Login member, long epoch) {
        assertThat(roleOf(member.userId())).isEqualTo("MEMBER");
        assertThat(trainerAccess.epoch(member.userId())).isEqualTo(epoch);
        assertThat(jdbc.queryForObject("SELECT status FROM trainer_applications WHERE user_id = ?",
            String.class, member.userId())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_audit_logs WHERE target_user_id = ?",
            Integer.class, member.userId())).isZero();
    }

    /** 신청을 내고 그 신청의 승인 경로를 돌려준다. */
    private String approvePath(Login member) throws Exception {
        send(post("/api/trainer-applications"),
            "{\"displayName\":\"합성 코치\",\"noticeVersion\":\"t1\",\"confirmed\":true}", token(member))
            .andExpect(status().isCreated());
        Long id = jdbc.queryForObject(
            "SELECT MAX(application_id) FROM trainer_applications WHERE user_id = ?", Long.class, member.userId());
        return "/api/admin/trainer-applications/" + id + "/approve";
    }

    private static String capacityPath(String accountId) {
        return "/api/admin/trainers/" + accountId + "/capacity";
    }

    private static String approval(String maxMembers) {
        return "{\"reasonCode\":\"OTHER\",\"maxMembers\":" + maxMembers + "}";
    }

    private static String limit(String maxMembers) {
        return "{\"maxMembers\":" + maxMembers + "}";
    }

    private Login newMember() {
        return newLogin("kakao", "k-" + UUID.randomUUID());
    }

    private Login newTrainer() throws Exception {
        Login member = newMember();
        send(post(approvePath(member)), approval("10"), masterToken).andExpect(status().isOk());
        clearInvocations(memberships);
        return member;
    }

    private Login newLogin(String provider, String subject) {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .nickname("n-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build());
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, user.getUserId(), provider, subject);
        return new Login(user.getUserId(), id);
    }

    private String token(Login login) {
        UserProfileEntity user = userRepository.findById(login.userId()).orElseThrow();
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), login.socialAccountId()), null, List.of()), null);
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String body, String token) throws Exception {
        request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(request);
    }

    private String roleOf(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
    }
}
