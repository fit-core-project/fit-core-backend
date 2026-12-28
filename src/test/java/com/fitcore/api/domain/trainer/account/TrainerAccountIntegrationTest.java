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
    "fit.trainer.enabled=true", // 승인할 때 실제 TrainerMemberships 로 정원을 저장한다.
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=google",
    "app.trainer.master.subject=" + TrainerAccountIntegrationTest.MASTER_SUBJECT,
    "app.trainer.applications-enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerAccountIntegrationTest {
    static final String MASTER_SUBJECT = "synthetic-master-account-test";
    private static final String REASON = "{\"reasonCode\":\"OTHER\"}";
    private static final String APPROVAL = "{\"reasonCode\":\"OTHER\",\"maxMembers\":10}";
    private static final String APPLICATION =
        "{\"displayName\":\"합성 코치\",\"noticeVersion\":\"t1\",\"confirmed\":true}";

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
    @Value("${jwt.secret}")
    private String jwtSecret;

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

        // 기존 관리 기능의 권한은 그대로다.
        read("/api/admin/exercises", token(legacyAdmin)).andExpect(status().isOk());
        read("/api/admin/exercises", token(member)).andExpect(status().isForbidden());
    }

    @Test
    void anotherIdentityLinkedToTheMasterAccountIsNotAnAdminLogin() throws Exception {
        String otherIdentity = attachIdentity(master.userId(), "naver", UUID.randomUUID().toString());

        read("/api/admin/audit-logs", token(master, otherIdentity)).andExpect(status().isForbidden());
        read("/api/admin/audit-logs", token(master, null)).andExpect(status().isForbidden());
        read("/api/trainer/me", token(master, otherIdentity)).andExpect(jsonPath("$.role").value("MEMBER"));
        read("/api/trainer/me", masterToken).andExpect(jsonPath("$.role").value("ADMIN"));
    }

    @Test
    void newMasterLoginDemotesThePreviousAdmin() {
        Login previous = master;
        signInMaster();

        assertThat(roleOf(previous.userId())).isEqualTo("MEMBER");
        assertThat(roleOf(master.userId())).isEqualTo("ADMIN");
    }

    @Test
    void approvalKeepsTheLoginAndRevocationEndsIt() throws Exception {
        Login member = newMember();
        String memberToken = token(member);
        // 요청에 역할을 넣어도 무시한다.
        write("/api/trainer-applications",
            "{\"displayName\":\"합성 코치\",\"noticeVersion\":\"t1\",\"confirmed\":true,\"role\":\"ADMIN\"}", memberToken)
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(trainerAccess.activeTrainer(member.userId())).isFalse();
        // 심사 중 재신청은 기존 신청을 돌려준다.
        write("/api/trainer-applications", APPLICATION, memberToken).andExpect(status().isOk());

        long epoch = trainerAccess.epoch(member.userId());
        String approve = "/api/admin/trainer-applications/" + applicationId(member) + "/approve";
        write(approve, APPROVAL, masterToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(true))
            .andExpect(jsonPath("$.trainerStatus").value("APPROVED"));
        write(approve, APPROVAL, masterToken).andExpect(jsonPath("$.changed").value(false));

        assertThat(trainerAccess.activeTrainer(member.userId())).isTrue();
        assertThat(trainerAccess.activeMember(member.userId())).isFalse();
        assertThat(trainerAccess.epoch(member.userId())).isEqualTo(epoch + 1);
        assertThat(trainerAccess.sameEpoch(member.userId(), epoch)).isFalse();
        read("/api/trainer/me", memberToken)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("TRAINER"))
            .andExpect(jsonPath("$.applicationStatus").value("APPROVED"));
        write("/api/trainer-applications", APPLICATION, memberToken).andExpect(status().isForbidden());

        write("/api/admin/trainers/" + member.userId() + "/revoke", REASON, masterToken)
            .andExpect(jsonPath("$.changed").value(true));

        assertThat(trainerAccess.activeTrainer(member.userId())).isFalse();
        assertThat(trainerAccess.epoch(member.userId())).isEqualTo(epoch + 2);
        read("/api/trainer/me", memberToken).andExpect(status().isUnauthorized());
        read("/api/trainer/me", token(member))
            .andExpect(jsonPath("$.role").value("MEMBER"))
            .andExpect(jsonPath("$.applicationStatus").value("REVOKED"));
    }

    /** 목 없이 실제 TrainerMemberships 와 이어서 확인한다. 입력 검사와 되돌리기는 TrainerCapacityAdminTest 에 있다. */
    @Test
    void approvalStoresTheCapacityAndTheMasterCanChangeIt() throws Exception {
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
    void tokenIssuedBeforeThisFeatureWorksUntilTheAccountChanges() throws Exception {
        Login member = newMember();
        String email = userRepository.findById(member.userId()).orElseThrow().getEmail();
        String legacyToken = Jwts.builder().setSubject(email).claim("auth", "ROLE_USER")
            .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS512)
            .setExpiration(new Date(System.currentTimeMillis() + 60_000)).compact();

        read("/api/profile/me", legacyToken).andExpect(status().isOk());
        write("/api/admin/accounts/" + member.userId() + "/suspend", REASON, masterToken);
        write("/api/admin/accounts/" + member.userId() + "/restore", REASON, masterToken);
        read("/api/profile/me", legacyToken).andExpect(status().isUnauthorized());
    }

    @Test
    void adminCannotActOnItselfAndRejectedApplicantsMustWait() throws Exception {
        write("/api/admin/accounts/" + master.userId() + "/suspend", REASON, masterToken)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SELF_ACTION_FORBIDDEN"));

        Login member = newMember();
        write("/api/trainer-applications", APPLICATION, token(member)).andExpect(status().isCreated());
        long rejected = applicationId(member);
        write("/api/admin/trainer-applications/" + rejected + "/reject", REASON, masterToken)
            .andExpect(jsonPath("$.changed").value(true));
        write("/api/admin/trainer-applications/" + rejected + "/approve", APPROVAL, masterToken)
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        write("/api/trainer-applications", APPLICATION, token(member))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("APPLICATION_COOLDOWN"));
        assertThat(trainerAccess.activeTrainer(member.userId())).isFalse();
    }

    @Test
    void applicationValidationAndCancel() throws Exception {
        Login member = newMember();
        String token = token(member);
        write("/api/trainer-applications",
            "{\"displayName\":\"공 인 코치\",\"noticeVersion\":\"t1\",\"confirmed\":true}", token)
            .andExpect(status().isBadRequest());
        write("/api/trainer-applications",
            "{\"displayName\":\"합성 코치\",\"noticeVersion\":\"t1\",\"confirmed\":false}", token)
            .andExpect(status().isBadRequest());

        write("/api/trainer-applications", APPLICATION, token).andExpect(status().isCreated());
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(delete("/api/trainer-applications/me")
                    .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
                .andExpect(status().isNoContent());
        }
        read("/api/trainer/me", token).andExpect(jsonPath("$.applicationStatus").value("NONE"));
        read("/api/trainer-applications/me", token).andExpect(status().isNotFound());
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
        write("/api/trainer-applications", APPLICATION, token(member)).andExpect(status().isCreated());
        write("/api/admin/trainer-applications/" + applicationId(member) + "/approve", APPROVAL, masterToken)
            .andExpect(status().isOk());
        return member;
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

    private long applicationId(Login login) {
        Long id = jdbc.queryForObject(
            "SELECT MAX(application_id) FROM trainer_applications WHERE user_id = ?", Long.class, login.userId());
        assertThat(id).isNotNull();
        return id;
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
