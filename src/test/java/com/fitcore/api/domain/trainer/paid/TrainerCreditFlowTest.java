package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.credit.CreditFixture.Balance;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * 화면의 요청부터 트레이너의 크레딧까지. 보안 필터, 컨트롤러, 횟수, 금액, 크레딧은 모두 실제이고 네트워크 전송만 가짜다.
 * 기능별 가격과 누가 내는지는 PaidRoutesAcceptanceTest 가 본다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-internal-token-0123456789", "ai.server.url=http://offline.invalid",
    "fit.trainer.enabled=true", "ai.paid.account-per-day=100", "ai.paid.global-per-day=10000",
    "ai.limits.global-per-minute=1000",
    "fit.trainer.cost.enabled=true", "fit.trainer.cost.evidence.cycle=true", "fit.trainer.cost.evidence.usage=true",
    "fit.trainer.cost.evidence.prices=true", "fit.trainer.cost.evidence.paid-disabled=true",
    "fit.trainer.cost.cycle.id=synthetic-credit-flow", "fit.trainer.cost.cycle.grant-usd=53",
    "fit.trainer.cost.cycle.external-usd=0", "fit.trainer.cost.cycle.qa-held-usd=15",
    "fit.trainer.cost.cycle.reserve-usd=5.30", "fit.trainer.cost.cycle.member-limit-usd=28.02",
    "fit.trainer.cost.cycle.trainer-limit-usd=4.67"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerCreditFlowTest {
    private static final String DIET = "/api/ai/parse-diet";
    private static final String SUPPLEMENT = "/api/ai/supplement-chat";
    private static final String KEY = "Idempotency-Key";

    /** AI 서버가 알려 주는 사용량. TIMEOUT 은 답이 없는 경우다. */
    private enum Usage { SETTLED, UNUSED, MISSING, TIMEOUT }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository users;
    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;

    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final List<String> createdUsers = new ArrayList<>();
    private volatile Usage usage = Usage.SETTLED;
    private UserProfileEntity coach;
    private UserProfileEntity member;

    @DynamicPropertySource
    static void currentCycle(DynamicPropertyRegistry properties) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        properties.add("fit.trainer.cost.cycle.starts-at", () -> now.minusSeconds(3600).toString());
        properties.add("fit.trainer.cost.cycle.expires-at", () -> now.plusSeconds(3600).toString());
        for (String feature : List.of("diet", "workout", "supplement", "routine")) {
            String prefix = "fit.trainer.cost.features." + feature + ".";
            properties.add(prefix + "model", () -> "synthetic");
            properties.add(prefix + "input-usd-per-million", () -> "1");
            properties.add(prefix + "output-usd-per-million", () -> "2");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call ->
            new MockClientHttpRequest(call.getArgument(1, HttpMethod.class), call.getArgument(0, URI.class)) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    sent.add(getURI().getPath());
                    if (usage == Usage.TIMEOUT) {
                        throw new SocketTimeoutException("synthetic");
                    }
                    String body = getURI().getPath().endsWith("/parse-diet") ? "{\"items\":[]}" : "{\"answer\":\"ok\"}";
                    var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    if (usage != Usage.MISSING) {
                        response.getHeaders().set("X-Fitcore-Reservation-Id",
                            getHeaders().getFirst("X-Fitcore-Reservation-Id"));
                        response.getHeaders().set("X-Fitcore-Usage", usage.name());
                    }
                    if (usage == Usage.SETTLED) {
                        response.getHeaders().set("X-Fitcore-Input-Tokens", "7");
                        response.getHeaders().set("X-Fitcore-Output-Tokens", "4");
                    }
                    return response;
                }
            });
        coach = user("TRAINER");
        member = newMember();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM ai_request_limits");
        jdbc.update("DELETE FROM ai_budget_reservations");
        for (String userId : createdUsers) {
            CreditFixture.clean(jdbc, userId);
            jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", userId);
        }
    }

    // ---------------------------------------------------------------- Idempotency-Key

    @Test
    void tenSimultaneousRequestsWithOneKeyMakeOneCallAndOneCharge() throws Exception {
        CreditFixture.fund(jdbc, coach.getUserId(), 1000);
        String key = key();

        List<String> answers = CreditFixture.together(10, i -> () -> code(send(DIET, member, key)));

        assertThat(answers).filteredOn("200"::equals).hasSize(1);
        assertThat(answers).filteredOn("409 AI_DUPLICATE_REQUEST"::equals).hasSize(9);
        assertThat(sent).hasSize(1);
        assertBalance(980, 20);

        // 나중에 온 중복은 하루 횟수도 쓰지 않는다.
        int counted = counted(member);
        send(DIET, member, key).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("AI_DUPLICATE_REQUEST"));
        assertThat(counted(member)).isEqualTo(counted);
        assertThat(sent).hasSize(1);
    }

    /** 키는 한 사람의 한 기능에만 유효하다. 다른 사람이 같은 키를 써도 막지도 알리지도 않는다. */
    @Test
    void aKeyBelongsToOnePersonAndOneFeatureAndPressingAgainIsANewCall() throws Exception {
        CreditFixture.fund(jdbc, coach.getUserId(), 1000);
        String key = key();

        send(DIET, member, key).andExpect(status().isOk());
        send(SUPPLEMENT, member, key).andExpect(status().isOk());
        send(DIET, coach, key).andExpect(status().isOk());
        send(DIET, newMember(), key).andExpect(status().isOk());
        send(DIET, member, key()).andExpect(status().isOk());
        for (int i = 0; i < 2; i++) {
            send(DIET, member).andExpect(status().isOk());
        }

        assertThat(sent).hasSize(7);
        assertBalance(1000 - 6 * 20 - 2, 6 * 20 + 2);
        // 키도, 어느 회원이 불렀는지도 차감에 남기지 않는다.
        assertThat(jdbc.queryForList("SELECT * FROM trainer_credit_charges").toString())
            .doesNotContain(key, member.getUserId());
        assertThat(jdbc.queryForList("SELECT * FROM ai_budget_reservations").toString())
            .doesNotContain(key, member.getUserId());
    }

    @Test
    void anUnusableKeyIsRefusedBeforeAnythingIsCounted() throws Exception {
        CreditFixture.fund(jdbc, coach.getUserId(), 1000);
        String valid = key();

        for (String[] keys : new String[][] {{""}, {"short"}, {"a".repeat(65)}, {valid + " x"}, {valid + "한"},
            {valid, valid}}) {
            send(DIET, member, keys).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AI_IDEMPOTENCY_KEY_INVALID"));
        }

        assertThat(sent).isEmpty();
        assertThat(counted(member)).isZero();
        assertBalance(1000, 0);
    }

    // ---------------------------------------------------------------- 결과에 따른 정산

    /** 모델을 부르지 않았다고 확인됐을 때만 돌려준다. */
    @ParameterizedTest
    @CsvSource({"SETTLED, 80, 20", "UNUSED, 100, 0", "MISSING, 80, 20", "TIMEOUT, 80, 20"})
    void creditsComeBackOnlyWhenNoModelWasCalled(Usage reported, long available, long spent) throws Exception {
        CreditFixture.fund(jdbc, coach.getUserId(), 100);
        usage = reported;

        send(DIET, member);

        assertThat(sent).hasSize(1);
        assertBalance(available, spent);
    }

    // ---------------------------------------------------------------- 함께 쓰는 잔액

    @Test
    void oneBalanceIsNeverOverspentByManyMembersAtOnce() throws Exception {
        CreditFixture.fund(jdbc, coach.getUserId(), 20);
        List<UserProfileEntity> callers = new ArrayList<>(List.of(coach, member));
        for (int i = 0; i < 8; i++) {
            callers.add(newMember());
        }

        List<String> answers = CreditFixture.together(callers.size(), i -> () -> code(send(DIET, callers.get(i))));

        assertThat(answers).filteredOn("200"::equals).hasSize(1);
        assertThat(answers).filteredOn("429 AI_CREDIT_EXHAUSTED"::equals).hasSize(9);
        assertThat(sent).hasSize(1);
        assertBalance(0, 20);
    }

    // ---------------------------------------------------------------- helpers

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private ResultActions send(String path, UserProfileEntity user, String... keys) throws Exception {
        var request = post(path).header(JwtFilter.AUTHORIZATION_HEADER, bearer(user))
            .contentType(MediaType.APPLICATION_JSON)
            .content(path.equals(DIET) ? "{\"text\":\"rice\"}" : "{\"question\":\"magnesium\"}");
        for (String key : keys) {
            request.header(KEY, key);
        }
        return mockMvc.perform(request);
    }

    /** 200, 또는 상태와 오류 코드 */
    private String code(ResultActions answer) throws Exception {
        MockHttpServletResponse response = answer.andReturn().getResponse();
        return response.getStatus() == 200 ? "200" : response.getStatus() + " "
            + json.readTree(response.getContentAsByteArray()).path("code").asText();
    }

    private void assertBalance(long available, long spent) {
        assertThat(CreditFixture.balance(jdbc, coach.getUserId())).isEqualTo(new Balance(available, 0, spent));
    }

    private int counted(UserProfileEntity user) {
        return jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = ?", Integer.class,
            "ACCOUNT:" + user.getUserId()).stream().mapToInt(Integer::intValue).sum();
    }

    private String bearer(UserProfileEntity user) {
        return "Bearer " + tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))), null);
    }

    private UserProfileEntity newMember() {
        UserProfileEntity user = user("MEMBER");
        CreditFixture.connect(jdbc, coach.getUserId(), user.getUserId());
        return user;
    }

    private UserProfileEntity user(String accountRole) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        createdUsers.add(user.getUserId());
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", accountRole, user.getUserId());
        return user;
    }
}
