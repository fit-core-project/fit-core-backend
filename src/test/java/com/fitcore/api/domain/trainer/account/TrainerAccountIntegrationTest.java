package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 실제 보안 필터 체인과 H2 로 역할·정지·토큰 무효화를 확인한다. 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", // 트레이너로 지정할 때 실제 TrainerMemberships 로 정원을 저장한다.
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + TrainerAccountIntegrationTest.MASTER_SUBJECT,
    "app.trainer.applications-enabled=true" // 예전 설정이 남아 있어도 신청 절차는 열리지 않는다.
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerAccountIntegrationTest {
    static final String MASTER_SUBJECT = "synthetic-master-account-test";
    private static final String REASON = "{\"reasonCode\":\"OTHER\"}";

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
    @Autowired
    private WithdrawnUserDataPurger purger;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Value("${jwt.secret}")
    private String jwtSecret;

    private Login master;
    private String masterToken;

    private record Login(String userId, String socialAccountId) {
    }

    @BeforeEach
    void signInMaster() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
        master = newLogin("kakao", MASTER_SUBJECT);
        masterBootstrapService.onVerifiedLogin(
            socialAccountRepository.findById(master.socialAccountId()).orElseThrow());
        masterToken = token(master);
    }

    @Test
    void onlyTheConfiguredMasterLoginCanUseAccountAdministration() throws Exception {
        Login member = newMember();
        Login legacyAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacyAdmin.userId());
        Login legacyManager = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_MANAGER' WHERE user_id = ?", legacyManager.userId());

        mockMvc.perform(get("/api/admin/audit-logs")).andExpect(status().isUnauthorized());
        for (Login other : List.of(member, legacyAdmin, legacyManager)) {
            read("/api/admin/audit-logs", token(other)).andExpect(status().isForbidden());
            write("/api/admin/accounts/" + member.userId() + "/suspend", REASON, token(other))
                .andExpect(status().isForbidden());
            assertThat(trainerAccess.activeTrainer(other.userId())).isFalse();
        }
        read("/api/admin/audit-logs", masterToken).andExpect(status().isOk());

        // 운동 관리도 기존 role 이 아니라 소유자 로그인으로만 열린다.
        read("/api/admin/exercises", masterToken).andExpect(status().isOk());
        for (Login other : List.of(member, legacyAdmin, legacyManager)) {
            read("/api/admin/exercises", token(other)).andExpect(status().isForbidden());
        }
    }

    @Test
    void anotherIdentityIsAnAdminLoginOnlyWhileLinkedToTheMasterAccount() throws Exception {
        String linked = attachIdentity(master.userId(), "naver", UUID.randomUUID().toString());

        read("/api/admin/audit-logs", token(master, linked)).andExpect(status().isOk());
        read("/api/trainer/me", token(master, linked)).andExpect(jsonPath("$.role").value("ADMIN"));

        // 연결을 해제한 소셜 계정과 다른 사용자의 소셜 계정으로는 로그인 자체가 되지 않는다.
        jdbc.update("DELETE FROM social_accounts WHERE id = ?", linked);
        for (String notLinked : List.of(linked, newMember().socialAccountId())) {
            read("/api/admin/audit-logs", token(master, notLinked)).andExpect(status().isUnauthorized());
            read("/api/trainer/me", token(master, notLinked)).andExpect(status().isUnauthorized());
        }
        // 어느 소셜 로그인인지 모르는 예전 토큰은 로그인은 되지만 관리자는 아니다.
        read("/api/admin/audit-logs", token(master, null)).andExpect(status().isForbidden());
        read("/api/trainer/me", token(master, null)).andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("MEMBER")).andExpect(jsonPath("$.owner").value(false));
        read("/api/trainer/me", masterToken).andExpect(jsonPath("$.role").value("ADMIN"));
    }

    @Test
    void newMasterLoginDemotesThePreviousAdmin() {
        Login previous = master;
        signInMaster();

        assertThat(roleOf(previous.userId())).isEqualTo("MEMBER");
        assertThat(roleOf(master.userId())).isEqualTo("ADMIN");
    }

    // ---------------------------------------------------------------- 역할 변경

    @Test
    void everyRoleChangeEndsEarlierLoginsAndIsAuditedOnce() throws Exception {
        Login account = newMember();
        long epoch = trainerAccess.epoch(account.userId());

        for (String role : List.of("TRAINER", "MEMBER")) {
            String oldToken = token(account);
            long before = trainerAccess.epoch(account.userId());

            write(rolePath(account), role(role), masterToken)
                .andExpect(status().isNoContent()).andExpect(content().string(""));

            assertThat(trainerAccess.activeTrainer(account.userId())).isEqualTo("TRAINER".equals(role));
            assertThat(trainerAccess.activeMember(account.userId())).isEqualTo("MEMBER".equals(role));
            assertThat(trainerAccess.sameEpoch(account.userId(), before)).isFalse();
            read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());

            // 같은 역할을 다시 보내면 성공하지만 새 로그인을 끊거나 이력을 더 남기지 않는다.
            String newToken = token(account);
            write(rolePath(account), role(role), masterToken).andExpect(status().isNoContent());
            read("/api/trainer/me", newToken).andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value(role)).andExpect(jsonPath("$.applicationStatus").value("NONE"));
        }

        assertThat(trainerAccess.epoch(account.userId())).isEqualTo(epoch + 2);
        read("/api/admin/audit-logs?targetId=" + account.userId(), masterToken)
            .andExpect(jsonPath("$.totalElements").value(2))
            .andExpect(jsonPath("$.content[0].action").value("TRAINER_REVOKED"))
            .andExpect(jsonPath("$.content[0].actorId").value(master.userId()))
            .andExpect(jsonPath("$.content[0].beforeState").value("TRAINER/ACTIVE"))
            .andExpect(jsonPath("$.content[0].afterState").value("MEMBER/ACTIVE"))
            .andExpect(jsonPath("$.content[1].action").value("TRAINER_GRANTED"))
            .andExpect(jsonPath("$.content[1].beforeState").value("MEMBER/ACTIVE"))
            .andExpect(jsonPath("$.content[1].afterState").value("TRAINER/ACTIVE"));
    }

    @Test
    void onlyTheMasterLoginCanChangeARole() throws Exception {
        Login member = newMember();
        Login trainer = newTrainer();
        Login legacyAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacyAdmin.userId());
        // account_role 만 ADMIN 이고 설정된 소유자 소셜 계정은 아닌 사용자
        Login forgedAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", forgedAdmin.userId());

        mockMvc.perform(post(rolePath(member)).contentType(MediaType.APPLICATION_JSON).content(role("TRAINER")))
            .andExpect(status().isUnauthorized());
        for (Login other : List.of(member, trainer, legacyAdmin, forgedAdmin)) {
            for (String role : List.of("TRAINER", "ADMIN")) {
                write(rolePath(member), role(role), token(other)).andExpect(status().isForbidden());
                write(rolePath(other), role(role), token(other)).andExpect(status().isForbidden());
            }
        }
        // 소유자 계정이라도 연결이 끊긴 로그인과 어느 소셜 로그인인지 모르는 토큰으로는 바꿀 수 없다.
        String otherIdentity = attachIdentity(master.userId(), "naver", UUID.randomUUID().toString());
        String linkedToken = token(master, otherIdentity);
        jdbc.update("DELETE FROM social_accounts WHERE id = ?", otherIdentity);
        write(rolePath(member), role("TRAINER"), linkedToken).andExpect(status().isUnauthorized());
        write(rolePath(member), role("TRAINER"), token(master, null)).andExpect(status().isForbidden());

        assertThat(roleOf(member.userId())).isEqualTo("MEMBER");
        assertThat(trainerAccess.epoch(member.userId())).isZero();
        assertThat(count("account_audit_logs", "target_user_id", member.userId())).isZero();

        // 소유자 계정에 연결된 동안에는 다른 소셜 로그인도 소유자의 로그인이다.
        String stillLinked = attachIdentity(master.userId(), "google", UUID.randomUUID().toString());
        write(rolePath(member), role("TRAINER"), token(master, stillLinked)).andExpect(status().isNoContent());
        assertThat(roleOf(member.userId())).isEqualTo("TRAINER");
    }

    /** 숫자는 enum 순서로, 배열은 첫 값으로 읽히면 안 된다. */
    @Test
    void onlyExactRoleNamesAreAccepted() throws Exception {
        Login member = newMember();
        for (String body : List.of("{}", "{\"role\":null}", "{\"role\":\"admin\"}", "{\"role\":\"ROLE_ADMIN\"}",
            "{\"role\":\"OWNER\"}", "{\"role\":\"trainer\"}", "{\"role\":\"TRAINER \"}", "{\"role\":\"\"}",
            "{\"role\":0}", "{\"role\":1}", "{\"role\":2}", "{\"role\":true}", "{\"role\":[\"TRAINER\"]}",
            "{\"role\":[\"ADMIN\"]}", "[]", "")) {
            assertThat(write(rolePath(member), body, masterToken).andReturn().getResponse().getStatus())
                .as(body).isEqualTo(400);
        }
        assertThat(roleOf(member.userId())).isEqualTo("MEMBER");
        assertThat(count("account_audit_logs", "target_user_id", member.userId())).isZero();
    }

    @Test
    void theRoleOfTheMasterOrAnInactiveAccountCannotChange() throws Exception {
        Login suspended = newTrainer();
        write("/api/admin/accounts/" + suspended.userId() + "/suspend", REASON, masterToken).andExpect(status().isOk());
        Login withoutStatus = newMember();
        jdbc.update("UPDATE user_profiles SET status = NULL WHERE user_id = ?", withoutStatus.userId());
        Login withdrawn = newMember();
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", withdrawn.userId());

        for (String role : List.of("TRAINER", "MEMBER", "ADMIN")) {
            write(rolePath(master), role(role), masterToken)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));
            for (Login refused : List.of(suspended, withoutStatus)) {
                write(rolePath(refused), role(role), masterToken)
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
            }
            for (String missing : List.of(withdrawn.userId(), UUID.randomUUID().toString())) {
                write("/api/admin/accounts/" + missing + "/role", role(role), masterToken)
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ACCOUNT_NOT_FOUND"));
            }
        }
        assertThat(roleOf(master.userId())).isEqualTo("ADMIN");
        assertThat(roleOf(suspended.userId())).isEqualTo("TRAINER");
        read("/api/admin/audit-logs", masterToken).andExpect(status().isOk());
    }

    /** 위임 근거 없이 ADMIN 값만 남은 계정은 권한이 없고, 소유자가 내릴 수 있다. */
    @Test
    void theMasterCanDemoteAnAdminThatWasNeverDelegated() throws Exception {
        Login forgedAdmin = newMember();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", forgedAdmin.userId());
        String forgedToken = token(forgedAdmin);
        read("/api/admin/audit-logs", forgedToken).andExpect(status().isForbidden());

        write(rolePath(forgedAdmin), role("MEMBER"), masterToken).andExpect(status().isNoContent());

        assertThat(roleOf(forgedAdmin.userId())).isEqualTo("MEMBER");
        read("/api/trainer/me", forgedToken).andExpect(status().isUnauthorized());
        read("/api/admin/audit-logs?targetId=" + forgedAdmin.userId(), masterToken)
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.content[0].action").value("ADMIN_REVOKED"))
            .andExpect(jsonPath("$.content[0].beforeState").value("ADMIN/ACTIVE"))
            .andExpect(jsonPath("$.content[0].afterState").value("MEMBER/ACTIVE"));
    }

    @Test
    void simultaneousChangesToOneAccountApplyOnce() throws Exception {
        Login member = newMember();
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> responses = Stream.generate(() -> workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return write(rolePath(member), role("TRAINER"), masterToken).andReturn().getResponse().getStatus();
            })).limit(2).toList();
            for (Future<Integer> response : responses) {
                assertThat(response.get(15, TimeUnit.SECONDS)).isEqualTo(204);
            }
        }
        assertThat(roleOf(member.userId())).isEqualTo("TRAINER");
        assertThat(trainerAccess.epoch(member.userId())).isEqualTo(1);
        assertThat(count("account_audit_logs", "target_user_id", member.userId())).isEqualTo(1);
        assertThat(count("trainer_capacity_audit", "trainer_id", member.userId())).isEqualTo(1);
    }

    /**
     * 요청이 대상의 잠금을 기다리는 동안 소유자가 바뀌면, 먼저 통과한 권한 확인으로 역할을 바꿀 수 없다.
     * 처음 지정할 때는 정원 저장도 권한을 다시 확인하므로, 그 확인이 없는 회원 전환까지 봐야 한다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"TRAINER", "MEMBER"})
    void aMasterReplacedWhileWaitingForTheTargetCannotChangeTheRole(String requested) throws Exception {
        Login target = "TRAINER".equals(requested) ? newMember() : newTrainer();
        String roleBefore = roleOf(target.userId());
        long epoch = trainerAccess.epoch(target.userId());
        int audited = count("account_audit_logs", "target_user_id", target.userId());
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Future<Integer> response = new TransactionTemplate(transactionManager).execute(transaction -> {
                jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE",
                    String.class, target.userId());
                Future<Integer> waiting = worker.submit(() ->
                    write(rolePath(target), role(requested), masterToken).andReturn().getResponse().getStatus());
                awaitBlockedSession();
                jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", master.userId());
                return waiting;
            });
            assertThat(response.get(15, TimeUnit.SECONDS)).isEqualTo(403);
        }
        assertThat(roleOf(target.userId())).isEqualTo(roleBefore).isNotEqualTo(requested);
        assertThat(trainerAccess.epoch(target.userId())).isEqualTo(epoch);
        assertThat(count("account_audit_logs", "target_user_id", target.userId())).isEqualTo(audited);
    }

    // ---------------------------------------------------------------- 없어진 신청 절차

    /** 예전 설정이 켜져 있어도 신청하거나 심사할 수 없다. */
    @Test
    void theApplicationWorkflowIsGone() throws Exception {
        Login member = newMember();
        long applicationId = oldApplication(member, "PENDING");
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_applications", Integer.class);

        write("/api/trainer-applications",
            "{\"displayName\":\"합성 코치\",\"noticeVersion\":\"t1\",\"confirmed\":true}", token(newMember()))
            .andExpect(status().isNotFound());
        read("/api/admin/trainer-applications", masterToken).andExpect(status().isNotFound());
        for (String decision : List.of("approve", "reject")) {
            write("/api/admin/trainer-applications/" + applicationId + "/" + decision,
                "{\"reasonCode\":\"OTHER\",\"maxMembers\":10}", masterToken).andExpect(status().isNotFound());
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_applications", Integer.class)).isEqualTo(before);
        assertThat(roleOf(member.userId())).isEqualTo("MEMBER");
    }

    @Test
    void oldApplicationsStayReadableAndOnlyAPendingOneCanBeCanceled() throws Exception {
        Login trainer = newTrainer();
        oldApplication(trainer, "APPROVED");
        read("/api/trainer/me", token(trainer)).andExpect(jsonPath("$.applicationStatus").value("APPROVED"));
        write(rolePath(trainer), role("MEMBER"), masterToken).andExpect(status().isNoContent());
        cancelApplication(trainer);
        read("/api/trainer/me", token(trainer))
            .andExpect(jsonPath("$.role").value("MEMBER")).andExpect(jsonPath("$.applicationStatus").value("REVOKED"));
        read("/api/trainer-applications/me", token(trainer)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("REVOKED")).andExpect(jsonPath("$.reasonCode").isEmpty());

        Login applicant = newMember();
        oldApplication(applicant, "PENDING");
        read("/api/trainer/me", token(applicant)).andExpect(jsonPath("$.applicationStatus").value("PENDING"));
        for (int i = 0; i < 2; i++) {
            cancelApplication(applicant);
        }
        read("/api/trainer/me", token(applicant)).andExpect(jsonPath("$.applicationStatus").value("NONE"));
        read("/api/trainer-applications/me", token(applicant)).andExpect(status().isNotFound());
    }

    /** 새로 남기지 않는 이력도 관리 이력에서 계속 읽을 수 있다. */
    @Test
    void auditRowsOfTheOldWorkflowAreStillListed() throws Exception {
        Login member = newMember();
        for (String action : List.of("APPLICATION_APPROVED", "APPLICATION_REJECTED")) {
            jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, reason_code, created_at)"
                + " VALUES (?, ?, ?, 'INCOMPLETE_APPLICATION', CURRENT_TIMESTAMP)", master.userId(), member.userId(), action);
        }
        read("/api/admin/audit-logs?targetId=" + member.userId(), masterToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(2))
            .andExpect(jsonPath("$.content[0].action").value("APPLICATION_REJECTED"));
    }

    // ---------------------------------------------------------------- 자격 취소, 정원, 정지

    @Test
    void revocationWithAReasonStillEndsTheTrainerRole() throws Exception {
        Login trainer = newTrainer();
        String oldToken = token(trainer);
        String revoke = "/api/admin/trainers/" + trainer.userId() + "/revoke";

        write(revoke, REASON, masterToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(true)).andExpect(jsonPath("$.role").value("MEMBER"));
        write(revoke, REASON, masterToken).andExpect(jsonPath("$.changed").value(false));

        assertThat(trainerAccess.activeTrainer(trainer.userId())).isFalse();
        read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());
        read("/api/trainer/me", token(trainer)).andExpect(jsonPath("$.role").value("MEMBER"));
    }

    /** 목 없이 실제 TrainerMemberships 와 이어서 확인한다. 입력 검사와 되돌리기는 TrainerCapacityAdminTest 에 있다. */
    @Test
    void grantStoresTheDefaultCapacityAndKeepsTheMastersChoiceAfterwards() throws Exception {
        Login trainer = newTrainer();
        String capacity = "/api/admin/trainers/" + trainer.userId() + "/capacity";

        read(capacity, masterToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.maxMembers").value(10))
            .andExpect(jsonPath("$.activeCount").value(0))
            .andExpect(jsonPath("$.remaining").value(10));
        mockMvc.perform(put(capacity).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + masterToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"maxMembers\":3}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.maxMembers").value(3))
            .andExpect(jsonPath("$.remaining").value(3));

        write(rolePath(trainer), role("MEMBER"), masterToken).andExpect(status().isNoContent());
        read(capacity, masterToken).andExpect(status().isConflict());
        write(rolePath(trainer), role("TRAINER"), masterToken).andExpect(status().isNoContent());
        read(capacity, masterToken).andExpect(jsonPath("$.maxMembers").value(3));
    }

    @Test
    void suspensionBlocksAtOnceAndRestoreRevivesNeitherTokensNorTrainerRole() throws Exception {
        Login trainer = newTrainer();
        String oldToken = token(trainer);
        long linkedEpoch = trainerAccess.epoch(trainer.userId());
        String suspend = "/api/admin/accounts/" + trainer.userId() + "/suspend";
        String restore = "/api/admin/accounts/" + trainer.userId() + "/restore";

        write(suspend, REASON, masterToken)
            .andExpect(jsonPath("$.status").value("BANNED"))
            .andExpect(jsonPath("$.trainerStatus").value("SUSPENDED"));
        write(suspend, REASON, masterToken).andExpect(jsonPath("$.changed").value(false));
        read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());
        assertThat(trainerAccess.activeTrainer(trainer.userId())).isFalse();
        assertThat(trainerAccess.sameEpoch(trainer.userId(), trainerAccess.epoch(trainer.userId()))).isFalse();

        write(restore, REASON, masterToken)
            .andExpect(jsonPath("$.status").value("ACTIVE"))
            .andExpect(jsonPath("$.role").value("MEMBER"));
        read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());
        read("/api/trainer/me", token(trainer)).andExpect(status().isOk());
        assertThat(trainerAccess.sameEpoch(trainer.userId(), linkedEpoch)).isFalse();
    }

    @Test
    void restoreKeepsTheTrainerRoleOnlyWhenAskedAndLinksStayDead() throws Exception {
        Login trainer = newTrainer();
        long linkedEpoch = trainerAccess.epoch(trainer.userId());
        write("/api/admin/accounts/" + trainer.userId() + "/suspend", REASON, masterToken);
        write("/api/admin/accounts/" + trainer.userId() + "/restore",
            "{\"reasonCode\":\"OTHER\",\"restoreTrainer\":true}", masterToken)
            .andExpect(jsonPath("$.trainerStatus").value("APPROVED"));

        assertThat(trainerAccess.activeTrainer(trainer.userId())).isTrue();
        assertThat(trainerAccess.sameEpoch(trainer.userId(), linkedEpoch)).isFalse();
    }

    @Test
    void concurrentProfileSaveCannotUndoASuspension() throws Exception {
        Login member = newMember();
        UserProfileEntity loadedBefore = userRepository.findById(member.userId()).orElseThrow();
        write("/api/admin/accounts/" + member.userId() + "/suspend", REASON, masterToken).andExpect(status().isOk());

        loadedBefore.updateDoms(List.of());
        userRepository.saveAndFlush(loadedBefore);

        assertThat(jdbc.queryForObject(
            "SELECT status FROM user_profiles WHERE user_id = ?", String.class, member.userId())).isEqualTo("BANNED");
        assertThat(trainerAccess.epoch(member.userId())).isEqualTo(1);
    }

    @Test
    void legacyTokenWithoutImmutableUserIdCannotSurviveRejoin() throws Exception {
        Login member = newMember();
        String email = userRepository.findById(member.userId()).orElseThrow().getEmail();
        String legacyToken = Jwts.builder().setSubject(email).claim("auth", "ROLE_USER")
            .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS512)
            .setExpiration(new Date(System.currentTimeMillis() + 60_000)).compact();

        read("/api/profile/me", legacyToken).andExpect(status().isUnauthorized());
        write("/api/admin/accounts/" + member.userId() + "/suspend", REASON, masterToken);
        write("/api/admin/accounts/" + member.userId() + "/restore", REASON, masterToken);
        read("/api/profile/me", legacyToken).andExpect(status().isUnauthorized());
    }

    @Test
    void adminCannotActOnItself() throws Exception {
        write("/api/admin/accounts/" + master.userId() + "/suspend", REASON, masterToken)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));
    }

    @Test
    void accountSearchShowsNoHealthDataOrRawEmail() throws Exception {
        Login member = newMember();
        String email = userRepository.findById(member.userId()).orElseThrow().getEmail();
        jdbc.update("UPDATE user_profiles SET name = 'synthetic-real-name', notes = 'synthetic-note',"
            + " body_weight_kg = 71.25 WHERE user_id = ?", member.userId());

        write("/api/admin/accounts/search",
            "{\"queryType\":\"EMAIL_EXACT\",\"query\":\"" + email + "\"}", masterToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.content[0].accountId").value(member.userId()))
            .andExpect(content().string(not(containsString(email))))
            .andExpect(content().string(not(containsString("synthetic-"))))
            .andExpect(content().string(not(containsString("71.25"))));
        write("/api/admin/accounts/search",
            "{\"queryType\":\"NICKNAME_PREFIX\",\"query\":\"%\"}", masterToken)
            .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void purgeDeletesApplicationsAndClearsIdsFromTheAuditLog() throws Exception {
        Login trainer = newTrainer();
        oldApplication(trainer, "APPROVED");
        assertThat(count("account_audit_logs", "target_user_id", trainer.userId())).isEqualTo(1);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), trainer.userId());
        assertThat(trainerAccess.epoch(trainer.userId())).isEqualTo(TrainerAccess.NO_EPOCH);
        assertThat(trainerAccess.sameEpoch(trainer.userId(), TrainerAccess.NO_EPOCH)).isFalse();

        purger.purgeUser(trainer.userId(), LocalDateTime.of(2100, 1, 1, 0, 0));

        assertThat(count("trainer_applications", "user_id", trainer.userId())).isZero();
        assertThat(count("account_audit_logs", "target_user_id", trainer.userId())).isZero();
        assertThat(count("user_profiles", "user_id", trainer.userId())).isZero();
    }

    // ---------------------------------------------------------------- helpers

    private Login newMember() {
        return newLogin("kakao", "k-" + UUID.randomUUID());
    }

    private Login newTrainer() throws Exception {
        Login member = newMember();
        write(rolePath(member), role("TRAINER"), masterToken).andExpect(status().isNoContent());
        return member;
    }

    private static String rolePath(Login account) {
        return "/api/admin/accounts/" + account.userId() + "/role";
    }

    private static String role(String role) {
        return "{\"role\":\"" + role + "\"}";
    }

    /** 신청을 받던 때의 기록. 이제는 API 로 만들 수 없다. */
    private long oldApplication(Login login, String status) {
        jdbc.update("INSERT INTO trainer_applications (user_id, status, display_name, notice_version, created_at)"
            + " VALUES (?, ?, 'synthetic', 't1', CURRENT_TIMESTAMP)", login.userId(), status);
        Long id = jdbc.queryForObject(
            "SELECT MAX(application_id) FROM trainer_applications WHERE user_id = ?", Long.class, login.userId());
        assertThat(id).isNotNull();
        return id;
    }

    private void cancelApplication(Login login) throws Exception {
        mockMvc.perform(delete("/api/trainer-applications/me")
                .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token(login)))
            .andExpect(status().isNoContent());
    }

    /** 다른 요청이 이 트랜잭션의 잠금을 기다리기 시작할 때까지 기다린다. H2 의 잠금 대기 한도보다 먼저 끝나야 한다. */
    private void awaitBlockedSession() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL",
            Integer.class) == 0) {
            assertThat(System.nanoTime()).as("잠금을 기다리는 요청이 없다").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private Login newLogin(String provider, String subject) {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .nickname("n-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build());
        return new Login(user.getUserId(), attachIdentity(user.getUserId(), provider, subject));
    }

    private String attachIdentity(String userId, String provider, String subject) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, userId, provider, subject);
        return id;
    }

    private String token(Login login) {
        return token(login, login.socialAccountId());
    }

    private String token(Login login, String socialAccountId) {
        UserProfileEntity user = userRepository.findById(login.userId()).orElseThrow();
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), socialAccountId), null, List.of()), null);
    }

    private ResultActions read(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token));
    }

    private ResultActions write(String path, String body, String token) throws Exception {
        return mockMvc.perform(post(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String roleOf(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private int count(String table, String column, String value) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
        return count == null ? 0 : count;
    }
}
