package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 소유자 한 명과 위임받은 관리자의 권한 경계. 실제 보안 필터 체인, 서명된 JWT, 연결된 소셜 계정, H2 로 확인한다.
 * 모든 식별자는 합성 값이다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    // 운영 MariaDB 의 기본 격리 수준. 잠금을 기다린 뒤 예전 값을 다시 읽는 실수가 드러난다.
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + DelegatedAdminFlowTest.OWNER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DelegatedAdminFlowTest {
    static final String OWNER_SUBJECT = "synthetic-owner-delegation";
    private static final String REASON = "{\"reasonCode\":\"OTHER\"}";
    private static final String KEEP_TRAINER = "{\"reasonCode\":\"OTHER\",\"restoreTrainer\":true}";
    private static final String AUDIT_LOGS = "/api/admin/audit-logs";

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
    private PlatformTransactionManager transactionManager;
    @Value("${jwt.secret}")
    private String jwtSecret;

    private Login owner;
    private String ownerToken;

    private record Login(String userId, String socialAccountId) {
    }

    /** 계정 한 건의 권한 상태와 이력 수. 거부된 요청 앞뒤로 비교한다. */
    private record State(Map<String, Object> account, int audits) {
    }

    @BeforeEach
    void signInOwner() {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", OWNER_SUBJECT);
        owner = newLogin("kakao", OWNER_SUBJECT);
        ownerLogin(owner);
        ownerToken = token(owner);
    }

    // ---------------------------------------------------------------- 소유자

    @Test
    void ownerAssignsEveryRoleAndEachChangeIsAuditedAndEndsTheSession() throws Exception {
        Login member = newMember();
        String before = "MEMBER";
        for (String role : List.of("TRAINER", "ADMIN", "TRAINER", "MEMBER", "ADMIN", "MEMBER")) {
            String oldToken = token(member);
            long epoch = trainerAccess.epoch(member.userId());

            changeRole(member, role, ownerToken).andExpect(status().isNoContent());

            assertThat(roleOf(member)).isEqualTo(role);
            assertThat(trainerAccess.epoch(member.userId())).isEqualTo(epoch + 1);
            read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());
            read("/api/trainer/me", token(member)).andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value(role))
                .andExpect(jsonPath("$.owner").value(false));
            read(AUDIT_LOGS, token(member))
                .andExpect("ADMIN".equals(role) ? status().isOk() : status().isForbidden());

            String action = "MEMBER".equals(role) ? before + "_REVOKED" : role + "_GRANTED";
            read(AUDIT_LOGS + "?targetId=" + member.userId(), ownerToken)
                .andExpect(jsonPath("$.content[0].action").value(action))
                .andExpect(jsonPath("$.content[0].actorId").value(owner.userId()))
                .andExpect(jsonPath("$.content[0].beforeState").value(before + "/ACTIVE"))
                .andExpect(jsonPath("$.content[0].afterState").value(role + "/ACTIVE"));

            // 같은 역할을 다시 지정하면 세션도 이력도 그대로다.
            State unchanged = state(member);
            changeRole(member, role, ownerToken).andExpect(status().isNoContent());
            assertThat(state(member)).isEqualTo(unchanged);
            before = role;
        }
    }

    @Test
    void roleRequestAcceptsOnlyTheThreeExactNames() throws Exception {
        Login member = newMember();
        State before = state(member);
        for (String body : List.of("{}", "{\"role\":null}", "{\"role\":2}", "{\"role\":\"admin\"}",
            "{\"role\":\"ROLE_ADMIN\"}", "{\"role\":\"OWNER\"}", "{\"role\":\" ADMIN\"}")) {
            write(account(member, "role"), body, ownerToken).andExpect(status().isBadRequest());
        }
        assertThat(state(member)).isEqualTo(before);
        changeRole(new Login(UUID.randomUUID().toString(), null), "ADMIN", ownerToken)
            .andExpect(status().isNotFound());
    }

    @Test
    void nobodyCanChangeTheOwnerNotEvenTheOwner() throws Exception {
        String delegate = token(newDelegate());
        State before = state(owner);

        for (String role : List.of("MEMBER", "TRAINER", "ADMIN")) {
            changeRole(owner, role, ownerToken).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));
            changeRole(owner, role, delegate).andExpect(status().isForbidden());
        }
        for (String path : List.of(account(owner, "suspend"), account(owner, "restore"), revokePath(owner))) {
            write(path, REASON, ownerToken).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));
            write(path, REASON, delegate).andExpect(status().isForbidden());
        }
        changeCapacity(owner, 5, delegate).andExpect(status().isForbidden());

        assertThat(state(owner)).isEqualTo(before);
        read(AUDIT_LOGS, ownerToken).andExpect(status().isOk());
    }

    @Test
    void ownerFlagFollowsTheExactKakaoAnchorInMeListAndDetail() throws Exception {
        Login delegate = newDelegate();
        // 이름이 같은 다른 제공자의 식별자는 소유자 표시와 무관하다.
        Login lookalike = newLogin("google", OWNER_SUBJECT + "-" + UUID.randomUUID());

        read("/api/trainer/me", ownerToken).andExpect(jsonPath("$.role").value("ADMIN"))
            .andExpect(jsonPath("$.owner").value(true));
        read("/api/trainer/me", token(delegate)).andExpect(jsonPath("$.role").value("ADMIN"))
            .andExpect(jsonPath("$.owner").value(false));
        read("/api/trainer/me", token(lookalike)).andExpect(jsonPath("$.role").value("MEMBER"))
            .andExpect(jsonPath("$.owner").value(false));

        for (String admin : List.of(ownerToken, token(delegate))) {
            for (Login account : List.of(owner, delegate, lookalike)) {
                boolean isOwner = account.equals(owner);
                read("/api/admin/accounts/" + account.userId(), admin).andExpect(status().isOk())
                    .andExpect(jsonPath("$.owner").value(isOwner));
                search(account, admin).andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.content[0].accountId").value(account.userId()))
                    .andExpect(jsonPath("$.content[0].owner").value(isOwner));
            }
        }
    }

    @Test
    void ownerKeepsEveryPrivilegeWithAnExplicitlyLinkedLogin() throws Exception {
        Login member = newMember();
        for (String provider : List.of("google", "naver")) {
            String linked = token(new Login(owner.userId(),
                attach(owner.userId(), provider, "linked-" + UUID.randomUUID())));

            read("/api/trainer/me", linked).andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.owner").value(true));
            changeRole(member, "ADMIN", linked).andExpect(status().isNoContent());
            read(AUDIT_LOGS, token(member)).andExpect(status().isOk());
            changeRole(member, "MEMBER", linked).andExpect(status().isNoContent());
        }
        read(AUDIT_LOGS, ownerToken).andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- 위임받은 관리자

    @Test
    void delegateUsesOrdinaryAdministrationOnNonAdmins() throws Exception {
        String delegate = token(newDelegate());
        Login member = newMember();
        Login trainer = newTrainer();

        read(AUDIT_LOGS, delegate).andExpect(status().isOk());
        search(member, delegate).andExpect(jsonPath("$.content[0].accountId").value(member.userId()));
        read("/api/admin/exercises", delegate).andExpect(status().isOk());
        write("/api/admin/exercises", "{\"nameKr\":\"합성 운동\",\"nameEn\":\"synthetic-" + UUID.randomUUID()
            + "\",\"primaryMuscle\":\"CHEST\",\"equipmentReq\":\"NONE\",\"difficultyTier\":1,\"efficiencyTier\":1,"
            + "\"painTriggers\":\"NONE\",\"movementType\":\"PUSH\"}", delegate).andExpect(status().isOk());

        changeCapacity(trainer, 7, delegate).andExpect(status().isOk()).andExpect(jsonPath("$.maxMembers").value(7));
        read("/api/admin/trainers/" + trainer.userId() + "/capacity", delegate)
            .andExpect(jsonPath("$.maxMembers").value(7));

        for (Login target : List.of(member, trainer)) {
            String role = roleOf(target);
            String oldToken = token(target);
            write(account(target, "suspend"), REASON, delegate).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BANNED")).andExpect(jsonPath("$.role").value(role));
            read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());
            write(account(target, "restore"), KEEP_TRAINER, delegate).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE")).andExpect(jsonPath("$.role").value(role));
            read("/api/trainer/me", oldToken).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void delegateCannotChangeAnyRoleThroughAnyRoute() throws Exception {
        Login self = newDelegate();
        String delegate = token(self);
        Login member = newMember();
        Login trainer = newTrainer();
        Login suspendedTrainer = newTrainer();
        write(account(suspendedTrainer, "suspend"), REASON, delegate).andExpect(status().isOk());

        for (Login target : List.of(member, trainer, suspendedTrainer, self, newDelegate())) {
            State before = state(target);
            for (String role : List.of("MEMBER", "TRAINER", "ADMIN")) {
                changeRole(target, role, delegate).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCOUNT_ACCESS_DENIED"));
            }
            write(revokePath(target), REASON, delegate).andExpect(status().isForbidden());
            assertThat(state(target)).isEqualTo(before);
        }

        // 트레이너 자격을 없애는 복구도 역할 변경이다.
        State suspended = state(suspendedTrainer);
        write(account(suspendedTrainer, "restore"), REASON, delegate).andExpect(status().isForbidden());
        assertThat(state(suspendedTrainer)).isEqualTo(suspended);
        write(account(suspendedTrainer, "restore"), REASON, ownerToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("MEMBER"));

        write(revokePath(trainer), REASON, ownerToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(true));
        assertThat(roleOf(trainer)).isEqualTo("MEMBER");
    }

    @Test
    void delegateCannotActOnAnyAdminButTheOwnerCan() throws Exception {
        Login self = newDelegate();
        String delegate = token(self);
        Login otherDelegate = newDelegate();
        Login suspendedDelegate = newDelegate();
        write(account(suspendedDelegate, "suspend"), REASON, ownerToken).andExpect(status().isOk());
        Login dormant = newDormantAdmin();

        for (Login target : List.of(otherDelegate, suspendedDelegate, dormant)) {
            State before = state(target);
            write(account(target, "suspend"), REASON, delegate).andExpect(status().isForbidden());
            write(account(target, "restore"), KEEP_TRAINER, delegate).andExpect(status().isForbidden());
            changeCapacity(target, 5, delegate).andExpect(status().isForbidden());
            assertThat(state(target)).isEqualTo(before);
        }
        State before = state(self);
        write(account(self, "suspend"), REASON, delegate).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));
        assertThat(state(self)).isEqualTo(before);

        String otherToken = token(otherDelegate);
        read(AUDIT_LOGS, otherToken).andExpect(status().isOk());
        write(account(otherDelegate, "suspend"), REASON, ownerToken).andExpect(status().isOk());
        read(AUDIT_LOGS, otherToken).andExpect(status().isUnauthorized());
    }

    // ---------------------------------------------------------------- 위임의 근거

    @Test
    void legacyRoleAndDormantAdminGrantNothingUntilTheOwnerDelegates() throws Exception {
        Login legacy = newMember();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacy.userId());
        Login dormant = newDormantAdmin();
        Login both = newDormantAdmin();
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", both.userId());

        for (Login login : List.of(legacy, dormant, both)) {
            assertNoAdmin(login);
        }

        // 역할 값이 이미 ADMIN 이어도 소유자가 지정하면 새 위임이 되고 이력이 남는다.
        String oldToken = token(dormant);
        changeRole(dormant, "ADMIN", ownerToken).andExpect(status().isNoContent());
        read(AUDIT_LOGS, oldToken).andExpect(status().isUnauthorized());
        read(AUDIT_LOGS, token(dormant)).andExpect(status().isOk());
        assertThat(lastAction(dormant)).isEqualTo("ADMIN_GRANTED");
    }

    @Test
    void onlyAGrantByThisOwnerToThisAccountAtThisEpochCounts() throws Exception {
        Login delegate = newDelegate();
        Login target = newDormantAdmin();
        long epoch = trainerAccess.epoch(target.userId());

        for (String actor : new String[] {null, delegate.userId(), target.userId(), UUID.randomUUID().toString(),
            owner.userId().toUpperCase()}) {
            insertAudit(actor, target, "ADMIN_GRANTED", epoch);
            assertNoAdmin(target);
        }
        for (Long otherEpoch : new Long[] {null, epoch - 1, epoch + 1}) {
            insertAudit(owner.userId(), target, "ADMIN_GRANTED", otherEpoch);
            assertNoAdmin(target);
        }
        for (String action : List.of("MASTER_BOOTSTRAPPED", "TRAINER_GRANTED", "ADMIN_REVOKED", "ACCOUNT_RESTORED")) {
            insertAudit(owner.userId(), target, "ADMIN_GRANTED", epoch);
            read(AUDIT_LOGS, token(target)).andExpect(status().isOk());
            insertAudit(owner.userId(), target, action, epoch);
            assertNoAdmin(target);
        }
    }

    @Test
    void endedDelegationNeverRevivesFromTheRoleValueAlone() throws Exception {
        Login revoked = newDelegate();
        String revokedToken = token(revoked);
        changeRole(revoked, "MEMBER", ownerToken).andExpect(status().isNoContent());
        read(AUDIT_LOGS, revokedToken).andExpect(status().isUnauthorized());
        setRole(revoked, "ADMIN");
        assertNoAdmin(revoked);

        // 정지를 우회해 상태만 되돌려도, 정식으로 복구해도 위임은 끝난 상태다.
        Login suspended = newDelegate();
        String suspendedToken = token(suspended);
        write(account(suspended, "suspend"), REASON, ownerToken).andExpect(status().isOk());
        read(AUDIT_LOGS, suspendedToken).andExpect(status().isUnauthorized());
        setStatus(suspended, "ACTIVE");
        read(AUDIT_LOGS, suspendedToken).andExpect(status().isUnauthorized());
        assertNoAdmin(suspended);
        setStatus(suspended, "BANNED");
        write(account(suspended, "restore"), KEEP_TRAINER, ownerToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("MEMBER"));
        setRole(suspended, "ADMIN");
        assertNoAdmin(suspended);

        changeRole(suspended, "ADMIN", ownerToken).andExpect(status().isNoContent());
        read(AUDIT_LOGS, token(suspended)).andExpect(status().isOk());
        read(AUDIT_LOGS, suspendedToken).andExpect(status().isUnauthorized());
    }

    @Test
    void purgedGrantHistoryClosesTheDelegation() throws Exception {
        Login delegate = newDelegate();
        String token = token(delegate);
        read(AUDIT_LOGS, token).andExpect(status().isOk());
        // 탈퇴한 소유자의 이력에서 actor 를 지우는 것과 같다.
        jdbc.update("UPDATE account_audit_logs SET actor_user_id = NULL WHERE target_user_id = ?", delegate.userId());
        read(AUDIT_LOGS, token).andExpect(status().isForbidden());
    }

    // ---------------------------------------------------------------- 소유자 확인

    @Test
    void ownerLoginKeepsValidDelegatesAndDemotesTheRest() throws Exception {
        Login delegate = newDelegate();
        String delegateToken = token(delegate);
        State before = state(delegate);
        Login dormant = newDormantAdmin();
        Login suspended = newDelegate();
        write(account(suspended, "suspend"), REASON, ownerToken).andExpect(status().isOk());

        ownerLogin(owner);

        assertThat(state(delegate)).isEqualTo(before);
        read(AUDIT_LOGS, delegateToken).andExpect(status().isOk());
        read(AUDIT_LOGS, ownerToken).andExpect(status().isOk());
        for (Login demoted : List.of(dormant, suspended)) {
            assertThat(roleOf(demoted)).isEqualTo("MEMBER");
            assertThat(lastAction(demoted)).isEqualTo("MASTER_REPLACED");
        }
        assertThat(state(suspended).account()).containsEntry("STATUS", "BANNED");
    }

    @Test
    void delegationStopsWhileTheOwnerIsUnknown() throws Exception {
        Login delegate = newDelegate();
        String delegateToken = token(delegate);
        String ownerIs = "UPDATE user_profiles SET %s WHERE user_id = ?";
        List<List<String>> outages = List.of(
            List.of("DELETE FROM social_accounts WHERE id = '" + owner.socialAccountId() + "' AND user_id = ?",
                "INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES ('"
                    + owner.socialAccountId() + "', ?, 'kakao', '" + OWNER_SUBJECT + "')"),
            List.of("UPDATE social_accounts SET provider_id = UPPER(provider_id) WHERE user_id = ?",
                "UPDATE social_accounts SET provider_id = LOWER(provider_id) WHERE user_id = ?"),
            List.of("UPDATE social_accounts SET provider = 'google' WHERE user_id = ?",
                "UPDATE social_accounts SET provider = 'kakao' WHERE user_id = ?"),
            List.of(ownerIs.formatted("status = 'BANNED'"), ownerIs.formatted("status = 'ACTIVE'")),
            List.of(ownerIs.formatted("is_deleted = 1"), ownerIs.formatted("is_deleted = 0")),
            List.of(ownerIs.formatted("account_role = 'MEMBER'"), ownerIs.formatted("account_role = 'ADMIN'")));

        for (List<String> outage : outages) {
            jdbc.update(outage.get(0), owner.userId());
            read(AUDIT_LOGS, delegateToken).andExpect(status().isForbidden());
            read("/api/trainer/me", delegateToken).andExpect(jsonPath("$.role").value("MEMBER"));
            assertThat(statusOf(AUDIT_LOGS, ownerToken)).isIn(401, 403);
            jdbc.update(outage.get(1), owner.userId());
            read(AUDIT_LOGS, delegateToken).andExpect(status().isOk());
        }
    }

    @Test
    void anotherOwnerDoesNotInheritDelegates() throws Exception {
        Login delegate = newDelegate();
        String delegateToken = token(delegate);
        Login previous = owner;
        String previousToken = ownerToken;

        signInOwner(); // 같은 카카오 식별자가 다른 계정에 연결된 새 소유자

        assertThat(owner.userId()).isNotEqualTo(previous.userId());
        for (Login demoted : List.of(delegate, previous)) {
            assertThat(roleOf(demoted)).isEqualTo("MEMBER");
        }
        read(AUDIT_LOGS, delegateToken).andExpect(status().isUnauthorized());
        read(AUDIT_LOGS, previousToken).andExpect(status().isUnauthorized());
        read(AUDIT_LOGS, ownerToken).andExpect(status().isOk());
        setRole(delegate, "ADMIN");
        assertNoAdmin(delegate);
    }

    // ---------------------------------------------------------------- 로그인 확인

    @Test
    void adminRequestsNeedASocialLoginThatStillBelongsToTheAccount() throws Exception {
        Login delegate = newDelegate();
        Login member = newMember();
        State before = state(member);
        for (Login admin : List.of(owner, delegate)) {
            // 이 계정에 연결되지 않은 소셜 계정을 적은 토큰은 관리자 여부를 따지기 전에 로그인부터 되지 않는다.
            for (String socialAccountId : List.of("", UUID.randomUUID().toString(), member.socialAccountId(),
                (admin == owner ? delegate : owner).socialAccountId(), admin.socialAccountId().toUpperCase() + " ")) {
                assertSignedOut(token(new Login(admin.userId(), socialAccountId)), member);
            }
            // 소셜 계정을 모르는 예전 토큰은 일반 로그인으로만 남는다.
            String unknown = token(new Login(admin.userId(), null));
            read(AUDIT_LOGS, unknown).andExpect(status().isForbidden());
            changeRole(member, "ADMIN", unknown).andExpect(status().isForbidden());
            read("/api/trainer/me", unknown).andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("MEMBER")).andExpect(jsonPath("$.owner").value(false));
        }

        // 로그인한 뒤 연결이 끊기거나 다른 계정으로 옮겨 가면 바로 끝난다.
        String linked = attach(delegate.userId(), "google", "g-" + UUID.randomUUID());
        String linkedToken = token(new Login(delegate.userId(), linked));
        read(AUDIT_LOGS, linkedToken).andExpect(status().isOk());
        jdbc.update("UPDATE social_accounts SET user_id = ? WHERE id = ?", member.userId(), linked);
        assertSignedOut(linkedToken, member);
        jdbc.update("DELETE FROM social_accounts WHERE id = ?", linked);
        assertSignedOut(linkedToken, member);
        assertThat(state(member)).isEqualTo(before);
        read(AUDIT_LOGS, token(delegate)).andExpect(status().isOk()); // 남은 로그인은 그대로 쓴다.
    }

    @Test
    void staleForgedSuspendedAndDeletedLoginsAreRejected() throws Exception {
        Login delegate = newDelegate();
        long epoch = trainerAccess.epoch(delegate.userId());
        read(AUDIT_LOGS, signed(delegate, epoch, jwtSecret)).andExpect(status().isOk());
        read(AUDIT_LOGS, signed(delegate, epoch - 1, jwtSecret)).andExpect(status().isUnauthorized());
        read(AUDIT_LOGS, signed(delegate, epoch + 1, jwtSecret)).andExpect(status().isUnauthorized());
        read(AUDIT_LOGS, signed(delegate, epoch, "x".repeat(80))).andExpect(status().isUnauthorized());
        // 토큰에 적힌 역할은 권한이 아니다.
        read(AUDIT_LOGS, signed(newMember(), 0, jwtSecret)).andExpect(status().isForbidden());

        String token = token(delegate);
        setStatus(delegate, "BANNED");
        read(AUDIT_LOGS, token).andExpect(status().isUnauthorized());
        setStatus(delegate, "ACTIVE");
        read(AUDIT_LOGS, token).andExpect(status().isOk());
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.now(), delegate.userId());
        read(AUDIT_LOGS, token).andExpect(status().isUnauthorized());
        mockMvc.perform(get(AUDIT_LOGS)).andExpect(status().isUnauthorized());
    }

    /** 위임받은 관리자의 요청이 대상의 잠금을 기다리는 동안 위임이 취소되면 아무것도 바꾸지 않는다. */
    @Test
    void delegationRevokedWhileWaitingForTheTargetStopsTheAction() throws Exception {
        Login delegate = newDelegate();
        String delegateToken = token(delegate);
        Login member = newMember();
        State before = state(member);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> suspension = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbc.queryForList("SELECT user_id FROM user_profiles WHERE user_id = ? FOR UPDATE", member.userId());
                Future<Integer> waiting = pool.submit(() ->
                    write(account(member, "suspend"), REASON, delegateToken).andReturn().getResponse().getStatus());
                awaitBlockedSession();
                TransactionTemplate separate = new TransactionTemplate(transactionManager);
                separate.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
                separate.executeWithoutResult(inner -> jdbc.update(
                    "UPDATE user_profiles SET account_role = 'MEMBER', access_epoch = access_epoch + 1,"
                        + " min_token_epoch = access_epoch + 1 WHERE user_id = ?", delegate.userId()));
                return waiting;
            });
            assertThat(suspension).isNotNull();
            assertThat(suspension.get(10, TimeUnit.SECONDS)).isEqualTo(403);
        } finally {
            pool.shutdownNow();
        }
        assertThat(state(member)).isEqualTo(before);
    }

    // ---------------------------------------------------------------- helpers

    private void assertNoAdmin(Login login) throws Exception {
        String token = token(login);
        read(AUDIT_LOGS, token).andExpect(status().isForbidden());
        read("/api/admin/exercises", token).andExpect(status().isForbidden());
        read("/api/trainer/me", token).andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("MEMBER"))
            .andExpect(jsonPath("$.owner").value(false));
    }

    /** 관리자 경로뿐 아니라 일반 경로에서도 로그인되지 않는다. */
    private void assertSignedOut(String token, Login target) throws Exception {
        read(AUDIT_LOGS, token).andExpect(status().isUnauthorized());
        changeRole(target, "ADMIN", token).andExpect(status().isUnauthorized());
        read("/api/trainer/me", token).andExpect(status().isUnauthorized());
    }

    private void awaitBlockedSession() {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(1));
        while (Instant.now().isBefore(deadline)) {
            Integer blocked = jdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL", Integer.class);
            if (blocked != null && blocked > 0) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("the suspension never waited for the locked account");
    }

    private Login newDelegate() throws Exception {
        Login login = newMember();
        changeRole(login, "ADMIN", ownerToken).andExpect(status().isNoContent());
        return login;
    }

    private Login newTrainer() throws Exception {
        Login login = newMember();
        changeRole(login, "TRAINER", ownerToken).andExpect(status().isNoContent());
        return login;
    }

    private Login newDormantAdmin() {
        Login login = newMember();
        setRole(login, "ADMIN");
        return login;
    }

    private Login newMember() {
        return newLogin("kakao", "k-" + UUID.randomUUID());
    }

    private Login newLogin(String provider, String subject) {
        UserProfileEntity user = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .nickname("n-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build());
        return new Login(user.getUserId(), attach(user.getUserId(), provider, subject));
    }

    private String attach(String userId, String provider, String subject) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            id, userId, provider, subject);
        return id;
    }

    /** 소셜 제공자가 확인한 로그인 직후에 실행되는 실제 처리. */
    private void ownerLogin(Login login) {
        masterBootstrapService.onVerifiedLogin(
            socialAccountRepository.findById(login.socialAccountId()).orElseThrow());
    }

    private String token(Login login) {
        UserProfileEntity user = userRepository.findById(login.userId()).orElseThrow();
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), login.socialAccountId()), null, List.of()), null);
    }

    /** ROLE_ADMIN 이라고 적은 토큰을 직접 만든다. */
    private String signed(Login login, long epoch, String secret) {
        return Jwts.builder()
            .setSubject(userRepository.findById(login.userId()).orElseThrow().getEmail())
            .claim("auth", "ROLE_ADMIN").claim("role", "ADMIN").claim("owner", true)
            .claim("uid", login.userId()).claim("aep", epoch).claim("sid", login.socialAccountId())
            .setIssuedAt(new Date())
            .setExpiration(new Date(System.currentTimeMillis() + 60_000))
            .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS512)
            .compact();
    }

    private void insertAudit(String actor, Login target, String action, Long epoch) {
        jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, access_epoch,"
            + " created_at) VALUES (?, ?, ?, ?, ?)", actor, target.userId(), action, epoch, LocalDateTime.now());
    }

    private void setRole(Login login, String role) {
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, login.userId());
    }

    private void setStatus(Login login, String status) {
        jdbc.update("UPDATE user_profiles SET status = ? WHERE user_id = ?", status, login.userId());
    }

    private String roleOf(Login login) {
        return jdbc.queryForObject(
            "SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, login.userId());
    }

    private String lastAction(Login login) {
        return jdbc.queryForObject("SELECT audit_action FROM account_audit_logs WHERE target_user_id = ?"
            + " ORDER BY audit_id DESC LIMIT 1", String.class, login.userId());
    }

    private State state(Login login) {
        Integer audits = jdbc.queryForObject(
            "SELECT COUNT(*) FROM account_audit_logs WHERE target_user_id = ?", Integer.class, login.userId());
        return new State(jdbc.queryForMap("SELECT account_role, status, access_epoch, min_token_epoch"
            + " FROM user_profiles WHERE user_id = ?", login.userId()), audits == null ? 0 : audits);
    }

    private static String account(Login login, String action) {
        return "/api/admin/accounts/" + login.userId() + "/" + action;
    }

    private static String revokePath(Login login) {
        return "/api/admin/trainers/" + login.userId() + "/revoke";
    }

    private ResultActions changeRole(Login target, String role, String token) throws Exception {
        return write(account(target, "role"), "{\"role\":\"" + role + "\"}", token);
    }

    private ResultActions changeCapacity(Login target, int maxMembers, String token) throws Exception {
        return mockMvc.perform(put("/api/admin/trainers/" + target.userId() + "/capacity")
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content("{\"maxMembers\":" + maxMembers + "}"));
    }

    private ResultActions search(Login account, String token) throws Exception {
        String email = userRepository.findById(account.userId()).orElseThrow().getEmail();
        return write("/api/admin/accounts/search",
            "{\"queryType\":\"EMAIL_EXACT\",\"query\":\"" + email + "\"}", token);
    }

    private int statusOf(String path, String token) throws Exception {
        return read(path, token).andReturn().getResponse().getStatus();
    }

    private ResultActions read(String path, String token) throws Exception {
        return mockMvc.perform(get(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token));
    }

    private ResultActions write(String path, String body, String token) throws Exception {
        return mockMvc.perform(post(path).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
