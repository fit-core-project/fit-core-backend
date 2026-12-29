package com.fitcore.api.domain.trainer.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.account.AccountAuditAction;
import com.fitcore.api.domain.trainer.account.OperatorGuard;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 실제 보안 필터, Flyway, H2 로 확인한다. 모든 식별자와 수치는 합성 값이다. */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + OperationsApiTest.OWNER_SUBJECT,
    "ai.paid.account-per-day=40",
    "ai.paid.global-per-day=1000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OperationsApiTest {
    static final String OWNER_SUBJECT = "synthetic-owner-operations-test";
    private static final String PATH = "/api/trainer/admin/operations";
    private static final String SHA = "ab".repeat(32);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerMemberships memberships;
    /** 따로 허용하지 않으면 false 다. 소유자는 OperatorGuard 없이도 통과해야 한다. */
    @MockitoBean
    private OperatorGuard operatorGuard;

    private Login owner;

    private record Login(String userId, String token) {
    }

    @BeforeEach
    void startEmpty() {
        for (String table : List.of("operations_evidence", "ai_budget_reservations", "ai_budget_cycles",
            "ai_request_limits", "account_audit_logs", "trainer_capacity_audit", "trainer_memberships", "trainer_links",
            "trainer_member_capacities", "trainer_privacy_consents", "social_accounts")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("DELETE FROM user_profiles");
        owner = login("ADMIN", OWNER_SUBJECT);
    }

    // ---- 권한 ----

    /** 역할 값도 소유자의 위임도 그것만으로는 권한이 아니다. 요청에 적은 다른 사람의 ID 는 보지 않는다. */
    @Test
    void onlyTheOwnerAndAllowedOperatorsCanRead() throws Exception {
        mockMvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        Login operator = login("MEMBER", subject());
        allow(operator);
        Login legacyAdmin = login("MEMBER", subject());
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", legacyAdmin.userId());
        Login adminWithoutDelegation = login("ADMIN", subject());
        Login delegate = delegate();
        mockMvc.perform(authorized(get("/api/admin/exercises"), delegate)).andExpect(status().isOk());
        for (Login other : List.of(login("MEMBER", subject()), login("TRAINER", subject()), legacyAdmin,
            adminWithoutDelegation, delegate)) {
            denied(read(other));
            for (Login claimed : List.of(owner, operator)) {
                denied(mockMvc.perform(authorized(get(PATH), other)
                    .param("userId", claimed.userId()).param("actorId", claimed.userId())));
            }
        }

        for (Login reader : List.of(owner, operator)) {
            read(reader).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
        }
    }

    /** 토큰은 그대로인데 권한만 끝난 경우. 다음 요청부터 막힌다. */
    @Test
    void accessEndsWithTheNextRequest() throws Exception {
        Login operator = login("MEMBER", subject());
        allow(operator);
        read(operator).andExpect(status().isOk());
        when(operatorGuard.allowed(operator.userId())).thenReturn(false);
        denied(read(operator));
        allow(operator);
        read(operator).andExpect(status().isOk());
        jdbc.update("DELETE FROM social_accounts WHERE user_id = ?", operator.userId());
        read(operator).andExpect(status().isUnauthorized());

        read(owner).andExpect(status().isOk());
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", subject(), owner.userId());
        denied(read(owner));
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", OWNER_SUBJECT, owner.userId());
        read(owner).andExpect(status().isOk());
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", owner.userId());
        denied(read(owner));
    }

    /** 어느 소셜 로그인인지 알 수 없는 예전 토큰. 로그인은 유지되지만 소유자도 운영자도 지표를 볼 수 없다. */
    @Test
    void aTokenWithoutItsSocialLoginIsNotEnough() throws Exception {
        Login operator = login("ADMIN", subject());
        allow(operator);
        for (Login reader : List.of(owner, operator)) {
            read(reader).andExpect(status().isOk());
            denied(read(new Login(reader.userId(), token(reader.userId(), null))));
        }
    }

    /**
     * /api/trainer/** 는 샌드박스에서 열려 있으므로 합성 계정으로 바뀐 요청이 통과하면 안 된다. OperatorGuard 가 잘못 허용해도
     * 마찬가지다.
     */
    @Test
    void aSandboxPersonaIsNeverAReader() throws Exception {
        createSandbox();
        when(operatorGuard.allowed(anyString())).thenReturn(true);
        for (String persona : List.of("TRAINER", "MEMBER_1")) {
            mockMvc.perform(authorized(get(PATH), owner).header(SandboxFilter.HEADER, persona))
                .andExpect(status().isForbidden())
                .andExpect(header().string(SandboxFilter.HEADER, persona))
                .andExpect(jsonPath("$.code").value("ACCOUNT_ACCESS_DENIED"));
        }
    }

    @Test
    void thereIsNoWayToChangeAnythingHere() throws Exception {
        for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            mockMvc.perform(authorized(request(method, PATH), owner)).andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("HTTP_405"));
        }
        Map<String, Integer> before = rowCounts();
        read(owner).andExpect(status().isOk());
        assertThat(rowCounts()).isEqualTo(before);
    }

    // ---- 내용 ----

    /** 기록이 없는 새 서버. 백업이 있다는 근거가 없으므로 정상으로 보이면 안 된다. */
    @Test
    void anEmptyServerReportsZerosAndNoProofOfABackup() throws Exception {
        read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.generatedAt").isString())
            .andExpect(jsonPath("$.level").value("CRITICAL"))
            .andExpect(jsonPath("$.aiUsage.level").value("OK"))
            .andExpect(jsonPath("$.aiUsage.date").value(today().toString()))
            .andExpect(jsonPath("$.aiUsage.usedCalls").value(0))
            .andExpect(jsonPath("$.aiUsage.limitCalls").value(1000))
            .andExpect(jsonPath("$.aiUsage.usedPercent").value(0))
            .andExpect(jsonPath("$.aiSettlement.level").value("OK"))
            .andExpect(jsonPath("$.aiSettlement.overdueCount").value(0))
            .andExpect(jsonPath("$.aiSettlement.oldestOverdueMinutes").value(nullValue()))
            .andExpect(jsonPath("$.memory.lowBelowMiB").value(400))
            .andExpect(jsonPath("$.memory.criticalAfterSeconds").value(300))
            .andExpect(jsonPath("$.backup.level").value("CRITICAL"))
            .andExpect(jsonPath("$.backup.lastSucceededAt").value(nullValue()))
            .andExpect(jsonPath("$.backup.lastRunFailed").value(false))
            .andExpect(jsonPath("$.restoreDrill.level").value("WARNING"))
            .andExpect(jsonPath("$.restoreDrill.lastPassedAt").value(nullValue()))
            .andExpect(jsonPath("$.membership.activeTrainers").value(0))
            .andExpect(jsonPath("$.membership.activeMemberships").value(0))
            .andExpect(jsonPath("$.consentRevision.noticeVersion").value(ConsentPurpose.SERVICE.version()))
            .andExpect(jsonPath("$.consentRevision.affectedMemberships").value(0));
    }

    @Test
    void usageSettlementAndEvidenceAreRead() throws Exception {
        aiCalls("GLOBAL", null, today(), 720);
        aiCalls("GLOBAL", null, today().minusDays(1), 999);
        aiCalls("ACCOUNT:" + owner.userId(), owner.userId(), today(), 500);
        Instant now = Instant.now();
        jdbc.update("INSERT INTO ai_budget_cycles (cycle_id, starts_at, expires_at, grant_micro, external_micro,"
                + " qa_held_micro, reserve_micro, member_limit_micro, trainer_limit_micro, created_at)"
                + " VALUES ('synthetic', ?, ?, 100000000, 0, 20000000, 10000000, 60000000, 10000000, ?)",
            utc(now.minus(Duration.ofDays(1))), utc(now.plus(Duration.ofDays(1))), utc(now));
        hold("HELD", now.minus(Duration.ofMinutes(9)));
        hold("HELD", now.minus(Duration.ofSeconds(11 * 60 + 30)));
        hold("HELD", now.minus(Duration.ofSeconds(14 * 60 + 30)));
        hold("SETTLED", now.minus(Duration.ofHours(5)));
        hold("UNUSED", now.minus(Duration.ofHours(5)));
        hold("UNKNOWN", now.minus(Duration.ofHours(5)));
        evidence("BACKUP", true, now.minus(Duration.ofMinutes(5 * 60 + 30)), Duration.ofMinutes(3));
        evidence("BACKUP", false, now.minus(Duration.ofHours(1)), Duration.ofMinutes(1));
        evidence("BACKUP", true, now.plus(Duration.ofDays(3)), Duration.ofMinutes(1));
        evidence("RESTORE_DRILL", true, now.minus(Duration.ofHours(9 * 24 + 1)), Duration.ofMinutes(21));

        read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.aiUsage.level").value("WARNING"))
            .andExpect(jsonPath("$.aiUsage.usedCalls").value(720))
            .andExpect(jsonPath("$.aiUsage.usedPercent").value(72))
            .andExpect(jsonPath("$.aiSettlement.level").value("WARNING"))
            .andExpect(jsonPath("$.aiSettlement.overdueCount").value(2))
            .andExpect(jsonPath("$.aiSettlement.oldestOverdueMinutes").value(14))
            .andExpect(jsonPath("$.aiSettlement.unknownCount").value(1))
            .andExpect(jsonPath("$.backup.level").value("WARNING"))
            .andExpect(jsonPath("$.backup.ageHours").value(5))
            .andExpect(jsonPath("$.backup.lastRunFailed").value(true))
            .andExpect(jsonPath("$.restoreDrill.level").value("OK"))
            .andExpect(jsonPath("$.restoreDrill.ageDays").value(9))
            .andExpect(jsonPath("$.restoreDrill.durationSeconds").value(1260));
    }

    /** 정원과 같은 기준으로 세고, 샌드박스의 합성 연결 열 개와 그 정원 이력은 세지 않는다. */
    @Test
    void onlyRealActiveMembershipsAreCounted() throws Exception {
        createSandbox();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE active_marker = 1", Integer.class))
            .as("The sandbox really is connected").isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_capacity_audit", Integer.class)).isPositive();

        Login full = login("TRAINER", subject());
        capacity(full, 1);
        approve(full, consented(ConsentPurpose.SERVICE.version()));
        Login open = login("TRAINER", subject());
        capacity(open, 5);
        approve(open, consented(ConsentPurpose.SERVICE.version()));
        // 승인한 뒤 회원 쪽이 바뀌어 더는 활성이 아닌 연결
        Login changed = consented(ConsentPurpose.SERVICE.version());
        approve(open, changed);
        jdbc.update("UPDATE user_profiles SET access_epoch = access_epoch + 1 WHERE user_id = ?", changed.userId());
        login("TRAINER", subject());
        Login suspended = login("TRAINER", subject());
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", suspended.userId());
        // 연결이 없는 회원의 예전 버전 동의. 철회한 동의는 세지 않는다.
        consented("2026-01-01.1");
        Login withdrawn = consented("2026-01-01.1");
        jdbc.update("UPDATE trainer_privacy_consents SET granted = 0 WHERE user_id = ?", withdrawn.userId());

        String body = read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.membership.level").value("OK"))
            .andExpect(jsonPath("$.membership.activeTrainers").value(3))
            .andExpect(jsonPath("$.membership.activeMemberships").value(2))
            .andExpect(jsonPath("$.membership.trainersAtCapacity").value(1))
            .andExpect(jsonPath("$.membership.trainersWithoutCapacity").value(1))
            .andExpect(jsonPath("$.membership.membersWithMultipleLinks").value(0))
            .andExpect(jsonPath("$.consentRevision.affectedMemberships").value(2))
            .andExpect(jsonPath("$.consentRevision.outdatedConsents").value(1))
            .andExpect(jsonPath("$.audit.counts[?(@.action == 'CAPACITY_CHANGED')].count").value(0))
            .andReturn().getResponse().getContentAsString();

        List<String> personal = new ArrayList<>(jdbc.queryForList("SELECT user_id FROM user_profiles", String.class));
        personal.addAll(jdbc.queryForList("SELECT email FROM user_profiles WHERE email IS NOT NULL", String.class));
        personal.addAll(jdbc.queryForList("SELECT nickname FROM user_profiles WHERE nickname IS NOT NULL", String.class));
        personal.addAll(jdbc.queryForList("SELECT link_id FROM trainer_links", String.class));
        assertThat(personal).hasSizeGreaterThan(20);
        assertThat(body).doesNotContain(personal).doesNotContain("@").doesNotContainIgnoringCase("usd");
    }

    /** V38 전부터 트레이너가 둘인 회원. 중지한 연결은 어느 수에도 없고, 다시 시작하면 모두 돌아온다. */
    @Test
    void pausedLinksAreLeftOutOfEveryCount() throws Exception {
        Login member = consented(ConsentPurpose.SERVICE.version());
        Login first = login("TRAINER", subject());
        Login second = login("TRAINER", subject());
        for (Login trainer : List.of(first, second)) {
            capacity(trainer, 1);
            approve(trainer, member);
        }
        expectLinks(2, 1);

        pause(first);
        expectLinks(1, 0);
        pause(second);
        expectLinks(0, 0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE active_marker = 1", Integer.class))
            .as("Paused links stay open").isEqualTo(2);

        jdbc.update("UPDATE trainer_links SET paused_at = NULL");
        expectLinks(2, 1);
    }

    /** 활성 조건을 하나씩만 어긋나게 한 연결. 정원 조회가 세지 않는 것은 지표도 세지 않아야 한다. */
    @Test
    void theCountsMatchTheCapacityOfEveryTrainer() throws Exception {
        List<String> endings = List.of(
            "UPDATE trainer_links SET paused_at = CURRENT_TIMESTAMP WHERE member_id = ?",
            "UPDATE trainer_links SET active_marker = NULL WHERE member_id = ?",
            "UPDATE trainer_links SET revoked_at = CURRENT_TIMESTAMP WHERE member_id = ?",
            "UPDATE trainer_links SET trainer_epoch = 1 WHERE member_id = ?",
            "UPDATE trainer_links SET member_epoch = 1 WHERE member_id = ?",
            "UPDATE trainer_memberships SET status = 'RELEASED', open_marker = NULL WHERE member_id = ?",
            "UPDATE user_profiles SET access_epoch = 1 WHERE user_id = ?",
            "UPDATE user_profiles SET access_epoch = 1"
                + " WHERE user_id = (SELECT trainer_id FROM trainer_links WHERE member_id = ?)",
            "UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
            "UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?",
            "UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?",
            "UPDATE trainer_privacy_consents SET purpose = 'SENSITIVE' WHERE user_id = ?",
            "UPDATE trainer_privacy_consents SET granted = 0 WHERE user_id = ?",
            "UPDATE trainer_privacy_consents SET notice_version = '2026-01-01.1' WHERE user_id = ?",
            "UPDATE trainer_privacy_consents SET access_epoch = 1 WHERE user_id = ?");
        for (String ending : endings) {
            Login trainer = login("TRAINER", subject());
            capacity(trainer, 1);
            Login member = consented(ConsentPurpose.SERVICE.version());
            approve(trainer, member);
            assertThat(memberships.capacity(trainer.userId()).activeCount()).as("before: " + ending).isOne();
            assertThat(jdbc.update(ending, member.userId())).as(ending).isOne();
            assertThat(memberships.capacity(trainer.userId()).activeCount()).as("after: " + ending).isZero();
        }
        Login full = login("TRAINER", subject());
        capacity(full, 2);
        Login unset = login("TRAINER", subject());
        for (Login trainer : List.of(full, full, unset)) {
            approve(trainer, consented(ConsentPurpose.SERVICE.version()));
        }
        assertThat(memberships.capacity(full.userId()).remaining()).isZero();
        assertThat(memberships.capacity(unset.userId()).activeCount()).isOne();

        read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.membership.activeTrainers").value(endings.size() + 2))
            .andExpect(jsonPath("$.membership.activeMemberships").value(3))
            .andExpect(jsonPath("$.membership.trainersAtCapacity").value(1))
            .andExpect(jsonPath("$.membership.trainersWithoutCapacity").value(1))
            .andExpect(jsonPath("$.consentRevision.affectedMemberships").value(3));
    }

    /** 소유자는 ADMIN 인 채로 트레이너를 겸한다. 회원이나 정원이 생긴 뒤부터 다른 트레이너와 같은 기준으로 센다. */
    @Test
    void theOwnerIsCountedOnlyOnceTheyCoach() throws Exception {
        expectSeats(owner, 0, 0, 0, 0);
        approve(owner, consented(ConsentPurpose.SERVICE.version()));
        expectSeats(owner, 1, 1, 0, 1);
        capacity(owner, 1);
        expectSeats(owner, 1, 1, 1, 0);
        assertThat(memberships.capacity(owner.userId()).activeCount()).as("same rule as the capacity").isOne();

        pause(owner);
        expectSeats(owner, 1, 0, 0, 0);
        assertThat(memberships.capacity(owner.userId()).activeCount()).isZero();
    }

    /** 회원과 정원이 있어도 ADMIN 역할이나 소유자의 위임만으로는 트레이너가 아니다. 소유자도 카카오 계정이 떨어지면 빠진다. */
    @Test
    void noOtherAdministratorIsCountedAsATrainer() throws Exception {
        Login operator = login("MEMBER", subject());
        allow(operator);
        for (Login admin : List.of(owner, login("ADMIN", subject()), delegate())) {
            capacity(admin, 1);
            approve(admin, consented(ConsentPurpose.SERVICE.version()));
        }
        expectSeats(operator, 1, 1, 1, 0);

        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", subject(), owner.userId());
        expectSeats(operator, 0, 0, 0, 0);
    }

    /** 화면 목록에 없던 역할 부여·회수도 0 건까지 모두 나오고, 정원 변경도 함께 보인다. */
    @Test
    void auditCountsCoverEveryActionInTheWindow() throws Exception {
        Instant now = Instant.now();
        for (Duration age : List.of(Duration.ZERO, Duration.ofDays(29), Duration.ofDays(31))) {
            jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, created_at)"
                + " VALUES (?, ?, 'TRAINER_GRANTED', ?)", owner.userId(), subject(), utc(now.minus(age)));
            // 계정이 지워지면 trainer_id 가 비지만 이력은 남는다.
            jdbc.update("INSERT INTO trainer_capacity_audit (trainer_id, actor_id, old_max, new_max, created_at)"
                + " VALUES (NULL, ?, 5, 6, ?)", owner.userId(), utc(now.minus(age)));
        }

        ResultActions response = read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.audit.windowDays").value(30))
            .andExpect(jsonPath("$.audit.counts[?(@.action == 'TRAINER_GRANTED')].count").value(2))
            .andExpect(jsonPath("$.audit.counts[?(@.action == 'ADMIN_REVOKED')].count").value(0))
            .andExpect(jsonPath("$.audit.counts[?(@.action == 'CAPACITY_CHANGED')].count").value(2));
        List<String> expected = Stream.concat(
            Stream.of(AccountAuditAction.values()).map(Enum::name), Stream.of("CAPACITY_CHANGED")).toList();
        response.andExpect(jsonPath("$.audit.counts.length()").value(expected.size()));
        for (int i = 0; i < expected.size(); i++) {
            response.andExpect(jsonPath("$.audit.counts[" + i + "].action").value(expected.get(i)));
        }
    }

    // ---- 장애 ----

    @Test
    void anUnreadableSectionIsUnknownAndTheRestStillWorks() throws Exception {
        evidence("BACKUP", true, Instant.now().minus(Duration.ofHours(1)), Duration.ofMinutes(3));
        withoutTable("operations_evidence", () -> read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.backup.level").value("UNKNOWN"))
            .andExpect(jsonPath("$.backup.lastSucceededAt").value(nullValue()))
            .andExpect(jsonPath("$.backup.lastRunFailed").value(nullValue()))
            .andExpect(jsonPath("$.backup.maxAgeHours").value(26))
            .andExpect(jsonPath("$.restoreDrill.level").value("UNKNOWN"))
            .andExpect(jsonPath("$.aiUsage.level").value("OK"))
            .andExpect(jsonPath("$.membership.level").value("OK"))
            .andExpect(jsonPath("$.level").value("UNKNOWN")));
        read(owner).andExpect(jsonPath("$.backup.level").value("OK"));
    }

    /** 활성 연결을 세지 못하면 그 수를 쓰는 두 항목만 UNKNOWN 이다. */
    @Test
    void aFailureCountingMembershipsStaysInItsOwnSections() throws Exception {
        login("TRAINER", subject());
        withoutTable("trainer_member_capacities", () -> read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.membership.level").value("UNKNOWN"))
            .andExpect(jsonPath("$.membership.activeMemberships").value(nullValue()))
            .andExpect(jsonPath("$.consentRevision.level").value("UNKNOWN"))
            .andExpect(jsonPath("$.consentRevision.affectedMemberships").value(nullValue()))
            .andExpect(jsonPath("$.consentRevision.noticeVersion").value(ConsentPurpose.SERVICE.version()))
            .andExpect(jsonPath("$.audit.level").value("OK")));
        read(owner).andExpect(jsonPath("$.membership.activeTrainers").value(1));
    }

    // ---- helpers ----

    private interface Check {
        void run() throws Exception;
    }

    /** 표를 잠시 감춰 실제 SQL 오류를 낸다. */
    private void withoutTable(String table, Check check) throws Exception {
        jdbc.execute("ALTER TABLE " + table + " RENAME TO hidden_by_test");
        try {
            check.run();
        } finally {
            jdbc.execute("ALTER TABLE hidden_by_test RENAME TO " + table);
        }
    }

    private void createSandbox() throws Exception {
        mockMvc.perform(authorized(post("/api/v1/admin/sandbox"), owner)).andExpect(status().isOk())
            .andExpect(jsonPath("$.ready").value(true));
    }

    private Login delegate() {
        Login delegate = login("ADMIN", subject());
        jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, access_epoch,"
                + " created_at) VALUES (?, ?, 'ADMIN_GRANTED', 0, ?)",
            owner.userId(), delegate.userId(), utc(Instant.now()));
        return delegate;
    }

    private Login consented(String version) {
        Login member = login("MEMBER", subject());
        jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version, generation,"
            + " access_epoch, granted_at) VALUES (?, 'SERVICE', 1, ?, 1, 0, ?)", member.userId(), version,
            utc(Instant.now()));
        return member;
    }

    private void approve(Login trainer, Login member) {
        String linkId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch,"
            + " active_marker, created_at) VALUES (?, ?, ?, 0, 0, 1, ?)", linkId, trainer.userId(), member.userId(),
            utc(Instant.now()));
        ApprovedLinkFixture.approve(jdbc, linkId);
    }

    private void pause(Login trainer) {
        assertThat(jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE trainer_id = ?", utc(Instant.now()),
            trainer.userId())).isOne();
    }

    /** 트레이너 둘의 정원이 모두 1 이라 활성 연결 수가 곧 빈자리 없는 트레이너 수다. */
    private void expectLinks(int active, int duplicated) throws Exception {
        read(owner).andExpect(status().isOk())
            .andExpect(jsonPath("$.membership.activeTrainers").value(2))
            .andExpect(jsonPath("$.membership.activeMemberships").value(active))
            .andExpect(jsonPath("$.membership.trainersAtCapacity").value(active))
            .andExpect(jsonPath("$.membership.membersWithMultipleLinks").value(duplicated))
            .andExpect(jsonPath("$.consentRevision.affectedMemberships").value(active));
    }

    private void expectSeats(Login reader, int trainers, int active, int atCapacity, int withoutCapacity) throws Exception {
        read(reader).andExpect(status().isOk())
            .andExpect(jsonPath("$.membership.level").value("OK"))
            .andExpect(jsonPath("$.membership.activeTrainers").value(trainers))
            .andExpect(jsonPath("$.membership.activeMemberships").value(active))
            .andExpect(jsonPath("$.membership.trainersAtCapacity").value(atCapacity))
            .andExpect(jsonPath("$.membership.trainersWithoutCapacity").value(withoutCapacity))
            .andExpect(jsonPath("$.consentRevision.affectedMemberships").value(active));
    }

    private void capacity(Login trainer, int maxMembers) {
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, ?, ?)",
            trainer.userId(), maxMembers, utc(Instant.now()));
    }

    private void aiCalls(String key, String userId, LocalDate day, int calls) {
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, user_id, reserved_calls) VALUES (?, ?, ?, ?)",
            key, day, userId, calls);
    }

    private void hold(String status, Instant createdAt) {
        jdbc.update("INSERT INTO ai_budget_reservations (reservation_id, request_id, cycle_id, pool, feature, model,"
                + " max_input, max_output, input_price_micro, output_price_micro, reserved_micro, status, created_at)"
                + " VALUES (?, ?, 'synthetic', 'MEMBER', 'DIET', 'synthetic', 10, 10, 1, 1, 100, ?, ?)",
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), status, utc(createdAt));
    }

    private void evidence(String kind, boolean succeeded, Instant finishedAt, Duration took) {
        Instant finished = finishedAt.truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("INSERT INTO operations_evidence (run_id, kind, succeeded, started_at, finished_at, archive_sha256,"
                + " archive_bytes, tables_checked, tables_mismatched) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.randomUUID().toString(), kind, succeeded ? 1 : 0, utc(finished.minus(took)), utc(finished),
            succeeded ? SHA : null, succeeded ? 1024L : null, succeeded ? 60 : null, succeeded ? 0 : null);
    }

    private Map<String, Integer> rowCounts() {
        Map<String, Integer> counts = new java.util.TreeMap<>();
        for (String table : jdbc.queryForList("SELECT table_name FROM information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' AND table_type = 'BASE TABLE'", String.class)) {
            counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM \"" + table + "\"", Integer.class));
        }
        return counts;
    }

    private Login login(String accountRole, String subject) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .nickname("n-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", accountRole, userId);
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, userId, subject);
        return new Login(userId, token(userId, socialAccountId));
    }

    private String token(String userId, String socialAccountId) {
        UserProfileEntity user = users.findById(userId).orElseThrow();
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), socialAccountId), null, List.of()), null);
    }

    private void allow(Login operator) {
        when(operatorGuard.allowed(operator.userId())).thenReturn(true);
    }

    private ResultActions read(Login login) throws Exception {
        return mockMvc.perform(authorized(get(PATH), login));
    }

    private static void denied(ResultActions response) throws Exception {
        response.andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("ACCOUNT_ACCESS_DENIED"))
            .andExpect(jsonPath("$.backup").doesNotExist());
    }

    private static MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, Login login) {
        return request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + login.token());
    }

    private static String subject() {
        return UUID.randomUUID().toString();
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Seoul"));
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
}
