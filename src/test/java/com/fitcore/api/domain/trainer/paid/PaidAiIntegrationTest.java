package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;

/**
 * 실제 보안 필터, 컨트롤러, aiRestClient 빈, H2 를 쓰고 네트워크 전송과 V22 금액 원장만 가짜로 바꾼다. 원장이 가짜라 크레딧은
 * 줄지 않는다. 실제로 줄어드는지는 TrainerCreditFlowTest 가 본다.
 * 여러 연결에서 커밋해야 하므로 테스트 트랜잭션을 쓰지 않고 직접 정리한다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=" + PaidAiIntegrationTest.TOKEN, "fit.trainer.cost.enabled=true",
    "fit.trainer.enabled=true",
    "ai.paid.account-per-day=3", "ai.paid.global-per-day=1000",
    "ai.limits.global-per-minute=1000" // 이 클래스의 정상 요청이 1분에 몰려도 메모리 전역 한도에 걸리지 않게 한다.
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class PaidAiIntegrationTest {
    static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final String RESERVATION = "11111111-2222-4333-8444-555555555555";
    private static final List<String> ROLES = List.of("MEMBER", "TRAINER", "ADMIN");
    private static final int CREDITS = 1000;

    private static final byte[] WEBM = {0x1a, 0x45, (byte) 0xdf, (byte) 0xa3, (byte) 0x87, 0x42, (byte) 0x82,
        (byte) 0x84, 'w', 'e', 'b', 'm'};
    private static final String ROUTINE_RESPONSE = """
        {"routineDraftId":"sample","generationStatus":"success","statusReasonCode":"none",
         "isFallback":false,"summaryTitle":"루틴","rationaleSummary":["운동"],"totalEstimatedTime":20,
         "warnings":[],"routineBlocks":[{"order":1,"exerciseId":"47","exerciseName":"푸시업",
         "primaryMuscles":["chest"],"equipmentType":"BODYWEIGHT","defaultRestSec":90,
         "exerciseRationale":"운동","substitutionCandidates":[],"prescription":[{"setIndex":1,
         "setType":"working","targetReps":10,"targetWeightKg":null,"targetRir":2,"targetRestSec":90}]}]}
        """;

    /** 백엔드에서 AI 서버를 부르는 모든 공개 경로. costFeature 가 null 이면 금액을 예약하지 않는다. */
    private enum Route {
        SUPPLEMENT("/api/ai/supplement-chat", "/supplement-chat", "{\"question\":\"magnesium\"}",
            "SUPPLEMENT", PaidAiFeature.SUPPLEMENT),
        EXERCISE_LOG("/api/ai/parse-log", "/parse-log", "{\"text\":\"bench 3x10\"}",
            "WORKOUT", PaidAiFeature.WORKOUT, PaidAiFeature.DIET),
        DIET("/api/ai/parse-diet", "/parse-diet", "{\"text\":\"rice\"}", "DIET", PaidAiFeature.DIET),
        STT("/api/ai/stt", "/stt", null, null, PaidAiFeature.WORKOUT),
        LEGACY_GENERATE("/api/ai/generate-routine", "/generate-routine",
            "{\"timeAvailableMin\":45,\"targetMuscles\":[\"chest\"],\"equipment\":[],\"painAreas\":[],\"domsData\":{}}",
            "ROUTINE", PaidAiFeature.ROUTINE),
        GENERATE("/api/routines/generate", "/generate-routine",
            "{\"targetSplitLabel\":\"push\",\"targetMuscles\":[\"chest\"],\"readinessLevel\":\"normal\","
                + "\"timeAvailableMin\":60,\"goal\":\"hypertrophy\"}", "ROUTINE", PaidAiFeature.ROUTINE);

        private final String path;
        private final String upstream;
        private final String body;
        private final String costFeature;
        private final Set<PaidAiFeature> features;

        Route(String path, String upstream, String body, String costFeature, PaidAiFeature... features) {
            this.path = path;
            this.upstream = upstream;
            this.body = body;
            this.costFeature = costFeature;
            this.features = Set.of(features);
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository users;
    @Autowired
    private AiClient aiClient;
    @Autowired
    private PaidAiLedger ledger;

    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;
    @MockitoBean
    private AiBudgetService budget;

    private final List<MockClientHttpRequest> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> createdUsers = new ArrayList<>();
    private HttpStatus upstreamStatus = HttpStatus.OK;
    private Map<String, String> receipt = Map.of();

    /** 크레딧이 넉넉한 트레이너. user 가 만드는 회원은 모두 이 트레이너와 연결된다. */
    private String coach;
    private UserProfileEntity member;

    /** 위임받은 관리자는 크레딧을 낼 트레이너가 없어서 외부 모델을 부르는 경로를 쓰지 못한다. */
    static Stream<Arguments> everyRouteForEveryRole() {
        return Stream.of(Route.values()).flatMap(route -> ROLES.stream()
            .filter(role -> route.costFeature == null || !role.equals("ADMIN"))
            .map(role -> Arguments.of(route, role)));
    }

    static Stream<Arguments> everyPaidModelRouteForEveryRole() {
        return everyRouteForEveryRole().filter(arguments -> ((Route) arguments.get()[0]).costFeature != null);
    }

    static Stream<Route> paidModelRoutes() {
        return Stream.of(Route.values()).filter(route -> route.costFeature != null);
    }

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM ai_request_limits");
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call -> {
            URI uri = call.getArgument(0);
            HttpMethod method = call.getArgument(1);
            var response = new MockClientHttpResponse(
                upstreamBody(uri.getPath()).getBytes(StandardCharsets.UTF_8), upstreamStatus);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            receipt.forEach(response.getHeaders()::set);
            var request = new MockClientHttpRequest(method, uri);
            request.setResponse(response);
            sent.add(request);
            return request;
        });
        when(budget.reserve(anyString(), anyString(), anyString(), anyString()))
            .thenReturn(new BudgetHold(RESERVATION, "synthetic-model", 32768, 1536));
        coach = user("TRAINER").getUserId();
        member = user("MEMBER");
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM ai_request_limits");
        for (String userId : createdUsers) {
            jdbc.update("DELETE FROM routine_drafts WHERE user_id = ?", userId);
            CreditFixture.clean(jdbc, userId);
            jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", userId);
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void suspendedOrDormantAccountsCannotReachAnyPaidRouteWhateverTheirRole(Route route) throws Exception {
        for (String accountStatus : List.of("BANNED", "SLEEP")) {
            for (String role : ROLES) {
                UserProfileEntity inactive = user(role);
                setStatus(inactive, accountStatus);
                call(route, inactive).andExpect(status().isUnauthorized());
                // 로그인 확인을 지난 직후에 정지돼도 AI 쪽에서 다시 확인해 막는다.
                mockMvc.perform(request(route).with(authentication(login(inactive))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("AI_APPROVAL_REQUIRED"));
            }
        }

        assertNothingSentOrCounted();
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void deletedAccountsAndAnonymousRequestsCannotReachAnyPaidRoute(Route route) throws Exception {
        String deleted = bearer(member);
        jdbc.update("UPDATE user_profiles SET is_deleted = 1 WHERE user_id = ?", member.getUserId());

        mockMvc.perform(request(route).header(JwtFilter.AUTHORIZATION_HEADER, deleted))
            .andExpect(status().isUnauthorized());
        mockMvc.perform(request(route).with(authentication(login(member)))).andExpect(status().isForbidden());
        mockMvc.perform(request(route)).andExpect(status().isUnauthorized());

        assertNothingSentOrCounted();
    }

    @ParameterizedTest
    @MethodSource("everyRouteForEveryRole")
    void everyRoleSendsOneCountedAndReservedRequest(Route route, String role, CapturedOutput output)
        throws Exception {
        member = user(role);
        receipt = Map.of("X-Fitcore-Reservation-Id", RESERVATION, "X-Fitcore-Usage", "SETTLED",
            "X-Fitcore-Input-Tokens", "900", "X-Fitcore-Output-Tokens", "80");

        // 정산용 헤더는 사용자에게 전달하지 않는다.
        call(route, member).andExpect(status().isOk())
            .andExpect(header().doesNotExist("X-Fitcore-Reservation-Id"))
            .andExpect(header().doesNotExist("X-Fitcore-Usage"));

        assertThat(sent).hasSize(1);
        MockClientHttpRequest request = sent.getFirst();
        assertThat(request.getURI().getPath()).isEqualTo("/api/ai" + route.upstream);
        // 클라이언트가 보낸 같은 이름의 헤더는 쓰지 않는다.
        assertThat(request.getHeaders().get("X-Fitcore-Internal-Token")).containsExactly(TOKEN);
        assertThat(request.getBodyAsString()).isNotEmpty().doesNotContain(member.getEmail(), TOKEN);
        assertThat(reserved("GLOBAL")).isEqualTo(1);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
        // 전체와 본인 말고는 아무에게도 차감하지 않는다.
        assertThat(rowCount()).isEqualTo(2 + route.features.size());
        for (PaidAiFeature feature : PaidAiFeature.values()) {
            assertThat(reservedFeature(feature)).as(feature.name()).isEqualTo(route.features.contains(feature) ? 1 : 0);
        }
        assertThat(output.getAll()).doesNotContain(TOKEN, RESERVATION);

        if (route.costFeature == null) {
            assertThat(request.getHeaders().get("X-Fitcore-Reservation-Id")).isNull();
            assertThat(request.getHeaders().get("X-Fitcore-Model")).isNull();
            verifyNoInteractions(budget);
            return;
        }
        assertThat(request.getHeaders().get("X-Fitcore-Reservation-Id")).containsExactly(RESERVATION);
        assertThat(request.getHeaders().get("X-Fitcore-Model")).containsExactly("synthetic-model");
        assertThat(request.getHeaders().get("X-Fitcore-Max-Input")).containsExactly("32768");
        assertThat(request.getHeaders().get("X-Fitcore-Max-Output")).containsExactly("1536");
        // 트레이너는 자기 크레딧을, 회원은 연결된 트레이너의 크레딧을 쓴다.
        verify(budget).reserve(anyString(), eq("MEMBER"), eq(route.costFeature),
            eq(role.equals("TRAINER") ? member.getUserId() : coach));
        verify(budget).settle(RESERVATION, "SETTLED", 900, 80);
        verifyNoMoreInteractions(budget);
    }

    /** 연결이 없거나, 끝났거나, 누구의 크레딧인지 하나로 정해지지 않으면 횟수도 금액도 건드리지 않고 거부한다. */
    @ParameterizedTest
    @MethodSource("paidModelRoutes")
    void nobodyToPayMeansNothingIsCountedReservedOrSent(Route route) throws Exception {
        UserProfileEntity unlinked = account("MEMBER");
        UserProfileEntity released = account("MEMBER");
        CreditFixture.release(jdbc, CreditFixture.connect(jdbc, coach, released.getUserId()));
        UserProfileEntity ambiguous = user("MEMBER");
        CreditFixture.connect(jdbc, user("TRAINER").getUserId(), ambiguous.getUserId());

        for (UserProfileEntity caller : List.of(unlinked, released, ambiguous, user("ADMIN"))) {
            call(route, caller).andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().doesNotExist("Retry-After"))
                .andExpect(jsonPath("$.code").value("AI_TRAINER_REQUIRED"));
            myUsage(caller).andExpect(status().isOk())
                .andExpect(jsonPath("$.approved").value(false))
                .andExpect(jsonPath("$.blockReason").value("AI_TRAINER_REQUIRED"))
                .andExpect(jsonPath("$.limits").isEmpty());
        }

        assertNothingSentOrCounted();
        verifyNoInteractions(budget);
    }

    /** 정지된 트레이너의 남은 크레딧은 아무도 쓰지 못한다. */
    @Test
    void aSuspendedTrainerPaysForNobody() throws Exception {
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", coach);

        call(Route.DIET, member).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("AI_TRAINER_REQUIRED"));

        assertNothingSentOrCounted();
        verifyNoInteractions(budget);
    }

    /** 요금보다 1 적으면 거부하고, 딱 맞으면 보낸다. 회원에게는 잔액을 알리지 않는다. */
    @ParameterizedTest
    @CsvSource({"EXERCISE_LOG, 1", "SUPPLEMENT, 2", "DIET, 20", "LEGACY_GENERATE, 30", "GENERATE, 30"})
    void theTrainerMustCoverTheWholePriceOfTheRoute(Route route, int price) throws Exception {
        String poor = account("TRAINER").getUserId();
        CreditFixture.fund(jdbc, poor, price - 1);
        member = account("MEMBER");
        CreditFixture.connect(jdbc, poor, member.getUserId());

        call(route, member).andExpect(status().isTooManyRequests())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(header().doesNotExist("Retry-After"))
            .andExpect(jsonPath("$.code").value("AI_CREDIT_EXHAUSTED"))
            .andExpect(jsonPath("$.length()").value(5))
            .andExpect(jsonPath("$.message", not(matchesPattern(".*[0-9].*"))));
        assertNothingSentOrCounted();
        verifyNoInteractions(budget);

        CreditFixture.fund(jdbc, poor, 1);
        call(route, member).andExpect(status().isOk());
        verify(budget).reserve(anyString(), eq("MEMBER"), eq(route.costFeature), eq(poor));
    }

    /** 본문에 다른 사람의 ID 를 적어도 로그인한 본인의 것만 보내고, 본인 한도와 크레딧에서 차감한다. */
    @Test
    void aTrainerCannotSpendOrSendAsAnotherUser() throws Exception {
        UserProfileEntity caller = user("TRAINER");

        mockMvc.perform(post(Route.LEGACY_GENERATE.path).header(JwtFilter.AUTHORIZATION_HEADER, bearer(caller))
            .contentType(MediaType.APPLICATION_JSON).content("""
                {"userId":"%s","timeAvailableMin":45,"targetMuscles":["chest"],"equipment":[],"painAreas":[],
                 "domsData":{}}
                """.formatted(member.getUserId()))).andExpect(status().isOk());

        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst().getBodyAsString()).contains(caller.getUserId())
            .doesNotContain(member.getUserId());
        assertThat(reserved("ACCOUNT:" + caller.getUserId())).isEqualTo(1);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isZero();
        verify(budget).reserve(anyString(), eq("MEMBER"), eq("ROUTINE"), eq(caller.getUserId()));
    }

    @Test
    void answerWithoutAReceiptIsDeliveredButTheHoldStays() throws Exception {
        call(Route.SUPPLEMENT, member).andExpect(status().isOk()).andExpect(jsonPath("$.answer").value("ok"));

        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
    }

    @ParameterizedTest
    @MethodSource("everyPaidModelRouteForEveryRole")
    void refusedBudgetIsReportedToEveryRoleAndNothingIsSent(Route route, String role) throws Exception {
        member = user(role);
        when(budget.reserve(any(), any(), any(), any())).thenThrow(new IllegalStateException("limit"));

        call(route, member).andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.code").value("AI_PAID_UNAVAILABLE"));

        assertThat(sent).isEmpty();
        // 횟수는 금액보다 먼저 예약하고 되돌리지 않는다.
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
    }

    @Test
    void combinedLogIsRefusedWholeWhenOnlyItsDietShareIsUsedUp() throws Exception {
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, user_id, reserved_calls)"
            + " VALUES (?, ?, ?, 10)", "FEATURE:DIET:" + member.getUserId(), today(), member.getUserId());

        call(Route.EXERCISE_LOG, member).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));

        assertThat(sent).isEmpty();
        verifyNoInteractions(budget);
        assertThat(reservedFeature(PaidAiFeature.WORKOUT)).isZero();
        assertThat(reservedFeature(PaidAiFeature.DIET)).isEqualTo(10);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isZero();
        assertThat(reserved("GLOBAL")).isZero();

        // 다른 기능의 한도는 그대로 남아 있다.
        call(Route.SUPPLEMENT, member).andExpect(status().isOk());
    }

    @ParameterizedTest
    @CsvSource({"ROUTINE, 5", "DIET, 10", "WORKOUT, 15", "SUPPLEMENT, 10", "IMAGE, 3"})
    void everyFeatureHasItsOwnDailyCapThatOtherSettingsCannotRaise(PaidAiFeature feature, int cap) {
        PaidAiLedger roomy = new PaidAiLedger(jdbc, transactionManager, 1000, 1000, Clock.systemUTC());
        for (int i = 0; i < cap; i++) {
            assertThat(roomy.reserve(member.getUserId(), Set.of(feature))).isTrue();
        }

        assertThat(roomy.reserve(member.getUserId(), Set.of(feature))).isFalse();
        assertThat(reservedFeature(feature)).isEqualTo(cap);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(cap);

        PaidAiFeature other = feature == PaidAiFeature.DIET ? PaidAiFeature.ROUTINE : PaidAiFeature.DIET;
        assertThat(roomy.reserve(member.getUserId(), Set.of(other))).isTrue();
        assertThat(roomy.reserve(user("MEMBER").getUserId(), Set.of(feature))).isTrue();
    }

    @Test
    void parallelRequestsCannotPassAFeatureCap() throws Exception {
        PaidAiLedger roomy = new PaidAiLedger(jdbc, transactionManager, 1000, 1000, Clock.systemUTC());
        List<Callable<Boolean>> attempts = Collections.nCopies(12,
            () -> roomy.reserve(member.getUserId(), Set.of(PaidAiFeature.ROUTINE)));

        assertThat(countAccepted(attempts)).isEqualTo(5);
        assertThat(reservedFeature(PaidAiFeature.ROUTINE)).isEqualTo(5);
        assertThat(reserved("GLOBAL")).isEqualTo(5);
    }

    @Test
    void aReservationWithoutAFeatureIsAProgrammingError() {
        assertThatThrownBy(() -> ledger.reserve(member.getUserId(), Set.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertNothingSentOrCounted();
    }

    /** 트레이너의 숫자에는 연결된 회원의 사용량이 섞이지 않는다. */
    @Test
    void aTrainerSeesTheLimitsAndOnlyTheirOwnUsageForToday() throws Exception {
        UserProfileEntity other = user("TRAINER");
        member = user("TRAINER");
        String linked = account("MEMBER").getUserId();
        CreditFixture.connect(jdbc, member.getUserId(), linked);
        assertThat(ledger.reserve(other.getUserId(), Set.of(PaidAiFeature.ROUTINE))).isTrue();
        assertThat(ledger.reserve(linked, Set.of(PaidAiFeature.ROUTINE))).isTrue();
        call(Route.EXERCISE_LOG, member).andExpect(status().isOk());

        myUsage(member).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.approved").value(true))
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.dayKst").value(today().toString()))
            .andExpect(jsonPath("$.blockReason").value(nullValue()))
            .andExpect(jsonPath("$.limits.length()").value(5))
            .andExpect(jsonPath("$.limits[*].feature")
                .value(contains("ROUTINE", "DIET", "WORKOUT", "SUPPLEMENT", "IMAGE")))
            .andExpect(jsonPath("$.limits[*].limit").value(contains(5, 10, 15, 10, 3)))
            .andExpect(jsonPath("$.limits[*].used").value(contains(0, 1, 1, 0, 0)))
            .andExpect(jsonPath("$.limits[*].remaining").value(contains(5, 9, 14, 10, 3)));
    }

    /** 회원 화면에는 한도도 사용량도 잔액도 없다. 쓸 수 있는지와 막힌 이유만 있다. */
    @Test
    void aMemberSeesNoNumbersAtAll() throws Exception {
        call(Route.EXERCISE_LOG, member).andExpect(status().isOk());

        myUsage(member).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.approved").value(true))
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.dayKst").value(today().toString()))
            .andExpect(jsonPath("$.blockReason").value(nullValue()))
            .andExpect(jsonPath("$.limits").isArray())
            .andExpect(jsonPath("$.limits").isEmpty())
            .andExpect(jsonPath("$.unlimited").value(false))
            .andExpect(jsonPath("$.length()").value(7)); // 여기 확인한 여섯 칸과 quotaScope 뿐이다.
    }

    @ParameterizedTest
    @ValueSource(strings = {"MEMBER", "TRAINER"})
    void usageExplainsWhyEverythingIsBlocked(String role) throws Exception {
        member = user(role);
        String payer = role.equals("TRAINER") ? member.getUserId() : coach;
        myUsage(member).andExpect(status().isOk())
            .andExpect(jsonPath("$.approved").value(true))
            .andExpect(jsonPath("$.blockReason").value(nullValue()));

        CreditFixture.fund(jdbc, payer, -CREDITS);
        myUsage(member).andExpect(status().isOk())
            .andExpect(jsonPath("$.approved").value(true))
            .andExpect(jsonPath("$.blockReason").value("AI_CREDIT_EXHAUSTED"));

        useUpTheAccountLimit(member);
        // 계정 전체 한도 3 이 찼다. 기능별로는 남아 있어도 더 쓸 수 없다.
        ResultActions blocked = myUsage(member).andExpect(status().isOk())
            .andExpect(jsonPath("$.blockReason").value("AI_RATE_LIMIT"));
        if (role.equals("TRAINER")) {
            blocked.andExpect(jsonPath("$.limits[3].remaining").value(7));
        } else {
            blocked.andExpect(jsonPath("$.limits").isEmpty());
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void usageIsClosedToAnonymousAndSuspendedAccounts() throws Exception {
        mockMvc.perform(get("/api/trainer/ai-budget/me")).andExpect(status().isUnauthorized());
        for (String role : ROLES) {
            UserProfileEntity suspended = user(role);
            setStatus(suspended, "BANNED");
            myUsage(suspended).andExpect(status().isUnauthorized());
            mockMvc.perform(get("/api/trainer/ai-budget/me").with(authentication(login(suspended))))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"));
        }
    }

    @ParameterizedTest
    @MethodSource("everyRouteForEveryRole")
    void exhaustedLimitStopsEveryRoleAndIsNeverDisguisedAsAFallback(Route route, String role) throws Exception {
        member = user(role);
        useUpTheAccountLimit(member);

        call(route, member).andExpect(status().isTooManyRequests())
            .andExpect(header().exists("Retry-After"))
            .andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));

        assertThat(sent).isEmpty();
        verifyNoInteractions(budget);
        assertThat(reserved("GLOBAL")).isEqualTo(3);
    }

    /** 사용량은 역할이 아니라 계정에 붙어 있다. */
    @Test
    void changingTheRoleOrHoldingLegacyAdminAuthorityDoesNotRefillTheLimit() throws Exception {
        useUpTheAccountLimit(member);
        CreditFixture.fund(jdbc, member.getUserId(), CREDITS); // 트레이너가 되면 자기 크레딧을 쓴다.

        for (String role : List.of("TRAINER", "ADMIN", "MEMBER")) {
            jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, member.getUserId());
            // 관리자는 크레딧을 낼 사람이 없어서 횟수를 보기 전에 거부된다. 크레딧이 없는 STT 로 횟수를 본다.
            call(role.equals("ADMIN") ? Route.STT : Route.GENERATE, member).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));
        }
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", member.getUserId());
        call(Route.GENERATE, member).andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));

        assertThat(sent).isEmpty();
        assertThat(reserved("GLOBAL")).isEqualTo(3);
    }

    /** 배포한 날에는 예전 버전이 만든 트레이너 행이 남아 있을 수 있다. */
    @Test
    void leftoverTrainerRowsNeitherBlockAnyoneNorGrow() throws Exception {
        String bucket = "TRAINER:" + user("TRAINER").getUserId();
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, reserved_calls) VALUES (?, ?, 1000000)",
            bucket, today());

        call(Route.DIET, member).andExpect(status().isOk());

        assertThat(reserved(bucket)).isEqualTo(1_000_000);
    }

    @Test
    void suspensionBlocksTheNextRequest() throws Exception {
        call(Route.DIET, member).andExpect(status().isOk());

        setStatus(member, "BANNED");
        call(Route.DIET, member).andExpect(status().isUnauthorized());

        assertThat(sent).hasSize(1);
        assertThat(reserved("GLOBAL")).isEqualTo(1);
    }

    @Test
    void callsThatSkipTheRoutesAreStillStoppedAtTheTransport() {
        AiRoutineRequest request = AiRoutineRequest.builder().timeAvailableMin(30).build();
        assertThatThrownBy(() -> aiClient.generateRoutine(request, null)).isInstanceOf(PaidAiException.class);

        // 로컬 데모 관리자와 같은 인증 정보
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            JwtFilter.DEMO_USER_ID, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertThatThrownBy(() -> aiClient.generateRoutine(request, null)).isInstanceOf(PaidAiException.class);

        assertNothingSentOrCounted();
    }

    @Test
    void refusedAccountsDoNotUseTheSharedInMemoryBudget() throws Exception {
        setStatus(member, "BANNED");
        // AiRequestLimiter 의 기본 한도는 분당 12건이다. 먼저 걸렸다면 13번째부터 429 가 된다.
        for (int i = 0; i < 15; i++) {
            mockMvc.perform(request(Route.SUPPLEMENT).with(authentication(login(member))))
                .andExpect(status().isForbidden());
        }
    }

    @Test
    void manualRecordsHistoryAndHealthNeverCountAsPaidCalls() throws Exception {
        String bearer = bearer(member);
        mockMvc.perform(post("/api/routines/drafts/manual").header(JwtFilter.AUTHORIZATION_HEADER, bearer))
            .andExpect(status().isOk());
        mockMvc.perform(get("/api/routines/finals").header(JwtFilter.AUTHORIZATION_HEADER, bearer))
            .andExpect(status().isOk());
        mockMvc.perform(get("/api/diet-logs/summary").param("date", "2026-12-28")
            .header(JwtFilter.AUTHORIZATION_HEADER, bearer)).andExpect(status().isOk());
        assertNothingSentOrCounted();

        mockMvc.perform(get("/api/ai/health")).andExpect(status().isOk()).andExpect(jsonPath("$.ai").value("up"));
        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst().getHeaders().getFirst("X-Fitcore-Internal-Token")).isNull();
        assertThat(rowCount()).isZero();
    }

    @Test
    void failedCallsStayCountedBecauseTheyMayHaveBeenCharged() throws Exception {
        upstreamStatus = HttpStatus.INTERNAL_SERVER_ERROR;

        call(Route.DIET, member).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("fallback"));

        assertThat(sent).hasSize(1);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
        verify(budget).reserve(anyString(), eq("MEMBER"), eq("DIET"), eq(coach));
        verify(budget).settle(RESERVATION, "UNKNOWN", null, null);
        verifyNoMoreInteractions(budget);
    }

    @Test
    void oneAccountAtItsCapTakesNothingFromAnother() {
        String other = user("TRAINER").getUserId();
        useUpTheAccountLimit(member);

        assertThat(reserve(member.getUserId())).isFalse();
        assertThat(reserve(other)).isTrue();

        assertThat(reserved("GLOBAL")).isEqualTo(4);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(3);
        assertThat(reserved("ACCOUNT:" + other)).isEqualTo(1);
    }

    @Test
    void parallelRequestsFromOneAccountCannotPassTheAccountCap() throws Exception {
        List<Callable<Boolean>> attempts = Collections.nCopies(12, () -> reserve(member.getUserId()));

        assertThat(countAccepted(attempts)).isEqualTo(3);
        assertThat(reserved("GLOBAL")).isEqualTo(3);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(3);
    }

    @Test
    void parallelRequestsFromDifferentAccountsAndRolesCannotPassTheGlobalCap() throws Exception {
        PaidAiLedger limited = new PaidAiLedger(jdbc, transactionManager, 10, 2, Clock.systemUTC());
        List<Callable<Boolean>> attempts = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String someone = user(ROLES.get(i % ROLES.size())).getUserId();
            attempts.add(() -> limited.reserve(someone, Set.of(PaidAiFeature.SUPPLEMENT)));
        }

        assertThat(countAccepted(attempts)).isEqualTo(2);
        assertThat(reserved("GLOBAL")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(reserved_calls) FROM ai_request_limits"
            + " WHERE bucket_key LIKE 'ACCOUNT:%'", Integer.class)).isEqualTo(2);
    }

    /** 확인된 소유자의 예약. 이미 다 쓴 본인 횟수 위에 이어서 세고, 전체 한도에서는 누구와도 똑같이 멈춘다. */
    @Test
    void parallelUnlimitedReservationsCountOnPastPersonalCapsButStopAtTheGlobalCap() throws Exception {
        PaidAiLedger limited = new PaidAiLedger(jdbc, transactionManager, 5, 9, Clock.systemUTC());
        String owner = member.getUserId();
        Set<PaidAiFeature> routine = Set.of(PaidAiFeature.ROUTINE);
        for (int i = 0; i < 5; i++) {
            assertThat(limited.reserve(owner, routine)).isTrue();
        }
        assertThat(limited.reserve(owner, routine)).isFalse();

        assertThat(countAccepted(Collections.nCopies(12, () -> limited.reserveUnlimited(owner, routine)))).isEqualTo(4);
        assertThat(reserved("GLOBAL")).isEqualTo(9);
        assertThat(reserved("ACCOUNT:" + owner)).isEqualTo(9);
        assertThat(reservedFeature(PaidAiFeature.ROUTINE)).isEqualTo(9);
        assertThat(limited.usage(owner).globalLimitReached()).isTrue();
        assertThat(limited.reserve(owner, routine)).isFalse();
    }

    @Test
    void callerRollbackDoesNotGiveTheReservationBack() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(reserve(member.getUserId())).isTrue();
            status.setRollbackOnly();
        });

        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
    }

    @Test
    void limitsResetAtMidnightInKoreaAndOldRowsAreRemoved() {
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, reserved_calls)"
            + " VALUES ('GLOBAL', '2026-11-01', 9)");
        PaidAiLedger lastMinute = ledgerAt("2026-12-28T14:59:00Z");
        Set<PaidAiFeature> routine = Set.of(PaidAiFeature.ROUTINE);
        for (int i = 0; i < 5; i++) {
            assertThat(lastMinute.reserve(member.getUserId(), routine)).isTrue();
        }
        assertThat(lastMinute.reserve(member.getUserId(), routine)).isFalse();
        assertThat(lastMinute.secondsUntilReset()).isEqualTo(60);
        PaidAiLedger.Usage before = lastMinute.usage(member.getUserId());
        assertThat(before.day()).isEqualTo(LocalDate.of(2026, 12, 28));
        assertThat(before.used()).containsEntry(PaidAiFeature.ROUTINE, 5).containsEntry(PaidAiFeature.DIET, 0);

        PaidAiLedger midnight = ledgerAt("2026-12-28T15:00:00Z");
        PaidAiLedger.Usage after = midnight.usage(member.getUserId());
        assertThat(after.day()).isEqualTo(LocalDate.of(2026, 12, 29));
        assertThat(after.used()).containsEntry(PaidAiFeature.ROUTINE, 0);
        assertThat(midnight.reserve(member.getUserId(), routine)).isTrue();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_request_limits WHERE usage_date = '2026-11-01'",
            Integer.class)).isZero();
    }

    private PaidAiLedger ledgerAt(String instant) {
        return new PaidAiLedger(jdbc, transactionManager, 10, 10,
            Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    /** 계정 한도만 볼 때 쓴다. 영양제 하루 한도 10 은 이 클래스의 계정 한도 3 보다 크다. */
    private boolean reserve(String userId) {
        return ledger.reserve(userId, Set.of(PaidAiFeature.SUPPLEMENT));
    }

    private void useUpTheAccountLimit(UserProfileEntity user) {
        for (int i = 0; i < 3; i++) {
            assertThat(reserve(user.getUserId())).isTrue();
        }
    }

    private void setStatus(UserProfileEntity user, String status) {
        jdbc.update("UPDATE user_profiles SET status = ? WHERE user_id = ?", status, user.getUserId());
    }

    private int reservedFeature(PaidAiFeature feature) {
        return reserved("FEATURE:" + feature + ":" + member.getUserId());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Seoul"));
    }

    private ResultActions myUsage(UserProfileEntity user) throws Exception {
        return mockMvc.perform(get("/api/trainer/ai-budget/me").header(JwtFilter.AUTHORIZATION_HEADER, bearer(user)));
    }

    private static String upstreamBody(String path) {
        return switch (path.substring(path.lastIndexOf('/'))) {
            case "/supplement-chat" -> "{\"answer\":\"ok\",\"sources\":[]}";
            case "/parse-log" -> "{\"diet_logs\":[],\"overall_summary\":\"ok\"}";
            case "/parse-diet" -> "{\"items\":[]}";
            case "/stt" -> "{\"text\":\"ok\",\"status\":\"success\"}";
            case "/health" -> "{\"ai\":\"up\",\"llm\":\"up\"}";
            default -> ROUTINE_RESPONSE;
        };
    }

    private ResultActions call(Route route, UserProfileEntity user) throws Exception {
        return mockMvc.perform(request(route).header(JwtFilter.AUTHORIZATION_HEADER, bearer(user))
            .header("X-Fitcore-Internal-Token", "forged-by-client"));
    }

    private static AbstractMockHttpServletRequestBuilder<?> request(Route route) {
        return route == Route.STT
            ? multipart(route.path).file(new MockMultipartFile("audio_file", "a.webm", "audio/webm", WEBM))
            : post(route.path).contentType(MediaType.APPLICATION_JSON).content(route.body);
    }

    private String bearer(UserProfileEntity user) {
        return "Bearer " + tokenProvider.createToken(login(user), null);
    }

    private static UsernamePasswordAuthenticationToken login(UserProfileEntity user) {
        return new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    /** 회원은 coach 와 연결하고 트레이너에게는 크레딧을 준다. 관리자에게는 낼 사람이 없다. */
    private UserProfileEntity user(String accountRole) {
        UserProfileEntity user = account(accountRole);
        if (accountRole.equals("TRAINER")) {
            CreditFixture.fund(jdbc, user.getUserId(), CREDITS);
        } else if (accountRole.equals("MEMBER")) {
            CreditFixture.connect(jdbc, coach, user.getUserId());
        }
        return user;
    }

    /** 연결도 크레딧도 없는 계정 */
    private UserProfileEntity account(String accountRole) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        createdUsers.add(user.getUserId());
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", accountRole, user.getUserId());
        return user;
    }

    private static long countAccepted(List<Callable<Boolean>> attempts) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(attempts.size());
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (Callable<Boolean> attempt : attempts) {
                results.add(executor.submit(() -> {
                    start.await();
                    return attempt.call();
                }));
            }
            start.countDown();
            long accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(20, TimeUnit.SECONDS)) {
                    accepted++;
                }
            }
            return accepted;
        } finally {
            executor.shutdownNow();
        }
    }

    private void assertNothingSentOrCounted() {
        assertThat(sent).isEmpty();
        assertThat(rowCount()).isZero();
    }

    private Integer rowCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_request_limits", Integer.class);
    }

    private int reserved(String bucket) {
        return jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = ?",
            Integer.class, bucket).stream().mapToInt(Integer::intValue).sum();
    }
}
