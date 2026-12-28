package com.fitcore.api.domain.trainer.cost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 실제 보안 필터, Flyway, JPA 트랜잭션 관리자로 확인한다. 모든 식별자·금액·단가는 합성 값이다.
 *
 * <p>SecurityConfig 를 연결하기 전에도 통과하도록 소유자에게 기존 ROLE_ADMIN 을 함께 준다. 연결 뒤 추가할 테스트는
 * cost-ledger-wiring.md 에 있다.
 */
@SpringBootTest(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=google",
    "app.trainer.master.subject=" + AiBudgetAdminApiTest.MASTER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiBudgetAdminApiTest {
    static final String MASTER_SUBJECT = "synthetic-master-cost-test";
    private static final String PATH = "/api/admin/ai-budget";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private AiBudgetService budget;

    private final List<String> userIds = new ArrayList<>();

    @DynamicPropertySource
    static void openSyntheticCycle(DynamicPropertyRegistry registry) {
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofDays(1));
        BudgetFixture.settings(
                "cycle.starts-at", start.toString(), "cycle.expires-at", start.plus(Duration.ofDays(30)).toString())
            .forEach((key, value) -> registry.add(AiBudgetConfig.PREFIX + key, () -> value));
    }

    /** 다른 테스트와 같은 H2 를 쓸 수 있어 원장과 관리자 역할을 남기지 않는다. */
    @BeforeEach
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM ai_budget_reservations");
        jdbc.update("DELETE FROM ai_budget_cycles");
        for (String userId : userIds) {
            jdbc.update("DELETE FROM social_accounts WHERE user_id = ?", userId);
            jdbc.update("UPDATE user_profiles SET role = 'ROLE_USER', account_role = 'MEMBER' WHERE user_id = ?", userId);
        }
    }

    @Test
    void onlyTheOwnerCanReadAndNoResponseIsCached() throws Exception {
        call(HttpMethod.GET, null).andExpect(status().isUnauthorized());
        call(HttpMethod.GET, login("ROLE_USER", "MEMBER", UUID.randomUUID().toString()))
            .andExpect(status().isForbidden());
        // 기존 ROLE_ADMIN 은 SecurityConfig 의 기존 규칙을 지나도 requireAdmin 에서 막힌다.
        call(HttpMethod.GET, login("ROLE_ADMIN", "MEMBER", UUID.randomUUID().toString()))
            .andExpect(status().isForbidden());
        call(HttpMethod.GET, login("ROLE_ADMIN", "ADMIN", UUID.randomUUID().toString()))
            .andExpect(status().isForbidden());
        call(HttpMethod.GET, owner()).andExpect(status().isOk());
    }

    @Test
    void ownerSeesAmountsAndNoIdentifiers() throws Exception {
        String requestId = UUID.randomUUID().toString();
        BudgetHold hold = budget.reserve(requestId, "MEMBER", "DIET");

        call(HttpMethod.GET, owner())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.cycleId").value("synthetic-grant-1"))
            .andExpect(jsonPath("$.expiresAt").isString())
            .andExpect(jsonPath("$.grantUsd").value("100.00"))
            .andExpect(jsonPath("$.externalUsd").value("0.00"))
            .andExpect(jsonPath("$.qaHeldUsd").value("20.00"))
            .andExpect(jsonPath("$.reserveUsd").value("10.00"))
            .andExpect(jsonPath("$.committedUsd").value("0.00"))
            .andExpect(jsonPath("$.heldUsd").value("1.00"))
            .andExpect(jsonPath("$.remainingUsd").value("63.999999"))
            .andExpect(jsonPath("$.usedPercent").value(31.0))
            .andExpect(jsonPath("$.state").value("OK"))
            .andExpect(jsonPath("$.pools[0].pool").value("MEMBER"))
            .andExpect(jsonPath("$.pools[0].limitUsd").value("60.00"))
            .andExpect(jsonPath("$.pools[0].heldUsd").value("1.00"))
            .andExpect(jsonPath("$.pools[0].remainingUsd").value("59.00"))
            .andExpect(jsonPath("$.pools[1].pool").value("TRAINER"))
            .andExpect(content().string(containsString("\"blockReason\":null")))
            .andExpect(jsonPath("$.blockReason").value(nullValue()))
            .andExpect(content().string(not(containsString(requestId))))
            .andExpect(content().string(not(containsString(hold.reservationId()))));
    }

    @Test
    void thereIsNoWayToChangeTheBudgetOverHttp() throws Exception {
        String owner = owner();
        for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            call(method, owner).andExpect(status().isMethodNotAllowed());
        }
    }

    /** 부르는 쪽 트랜잭션이 되돌려져도 예약과 정산은 남는다. */
    @Test
    void reservationCommitsOnItsOwn() {
        TransactionTemplate caller = new TransactionTemplate(transactionManager);
        BudgetHold hold = caller.execute(status -> {
            status.setRollbackOnly();
            return budget.reserve(UUID.randomUUID().toString(), "MEMBER", "DIET");
        });
        assertThat(budget.adminView().heldUsd()).isEqualTo("1.00");

        caller.executeWithoutResult(status -> {
            status.setRollbackOnly();
            budget.settle(hold.reservationId(), "SETTLED", 100, 10);
        });
        assertThat(budget.adminView().heldUsd()).isEqualTo("0.00");
        assertThat(budget.adminView().committedUsd()).isEqualTo("0.0325");
    }

    /** 모든 응답이 no-store 인지 함께 확인한다. */
    private ResultActions call(HttpMethod method, String token) throws Exception {
        var builder = request(method, PATH);
        if (token != null) {
            builder.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
        }
        return mockMvc.perform(builder)
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
    }

    private String owner() {
        return login("ROLE_ADMIN", "ADMIN", MASTER_SUBJECT);
    }

    private String login(String role, String accountRole, String subject) {
        String userId = userRepository.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test")
            .nickname("n-" + UUID.randomUUID())
            .status(UserStatus.ACTIVE)
            .build()).getUserId();
        userIds.add(userId);
        jdbc.update("UPDATE user_profiles SET role = ?, account_role = ? WHERE user_id = ?", role, accountRole, userId);
        String socialAccountId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'google', ?)",
            socialAccountId, userId, subject);
        UserProfileEntity user = userRepository.findById(userId).orElseThrow();
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), socialAccountId), null, List.of()), null);
    }
}
