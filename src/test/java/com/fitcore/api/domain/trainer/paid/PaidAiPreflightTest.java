package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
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
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;
import com.fitcore.api.domain.trainer.credit.CreditFixture;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;

/**
 * 실제 선불 설정에서 AI 서버의 준비 확인이 모든 한도, 예약, 기록보다 먼저인지 본다. 보안 필터, 컨트롤러, H2 는 실제이고
 * 네트워크 전송만 가짜다. 선불 기간은 날짜가 고정돼 있어 원장은 가짜로 두고, 원장 자체는 AiBudgetPrepaidLedgerTest 가 본다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=" + PaidAiPreflightTest.TOKEN, "ai.server.url=http://" + PaidAiPreflightTest.HOST,
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=100000", "ai.limits.global-per-minute=1000",
    "fit.trainer.enabled=true", "fit.trainer.cost.enabled=true", "fit.trainer.cost.mode=PREPAID", "fit.trainer.cost.prepaid.available-usd=44.08",
    "fit.trainer.cost.evidence.prepaid-approved=true", "fit.trainer.cost.evidence.autoreload-disabled=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.features.diet.model=synthetic", "fit.trainer.cost.features.diet.input-usd-per-million=1",
    "fit.trainer.cost.features.diet.output-usd-per-million=2"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class PaidAiPreflightTest {
    static final String TOKEN = "synthetic-internal-token-0123456789";
    static final String HOST = "private-ai.invalid";
    private static final String RESERVATION = "11111111-2222-4333-8444-555555555555";
    private static final String ASK = "GET /internal/ai/paid-readiness";
    private static final String ALL = "[\"ROUTINE\",\"DIET\",\"WORKOUT\",\"SUPPLEMENT\"]";
    private static final String READY = "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}";
    private static final String NOT_READY = "{\"paidReady\":false,\"readyFeatures\":[]}";
    private static final String ROUTINE = """
        {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal","timeAvailableMin":60,
         "goal":"hypertrophy"}
        """;

    /** 외부 모델을 쓰는 네 기능과, 루틴을 부르는 두 번째 주소. */
    private enum Route {
        GENERATE_ROUTINE("/api/ai/generate-routine", "/generate-routine", ROUTINE, "ROUTINE"),
        ROUTINES_GENERATE("/api/routines/generate", "/generate-routine", ROUTINE, "ROUTINE"),
        PARSE_LOG("/api/ai/parse-log", "/parse-log", "{\"text\":\"bench 3x10\"}", "WORKOUT"),
        PARSE_DIET("/api/ai/parse-diet", "/parse-diet", "{\"text\":\"rice\"}", "DIET"),
        SUPPLEMENT_CHAT("/api/ai/supplement-chat", "/supplement-chat", "{\"question\":\"magnesium\"}", "SUPPLEMENT");

        private final String path;
        private final String upstream;
        private final String body;
        private final String feature;

        Route(String path, String upstream, String body, String feature) {
            this.path = path;
            this.upstream = upstream;
            this.body = body;
            this.feature = feature;
        }
    }

    /** 준비됐다고 볼 수 없는 답. MISSING 은 요청한 기능만 뺀 목록이다. */
    private enum Refusal {
        LEGACY_HOST(404, READY), UNAUTHORIZED(401, READY), FORBIDDEN(403, READY), REDIRECT(302, READY),
        SERVER_ERROR(500, READY), OVERLOADED(503, READY), ACCEPTED(202, READY),
        PAID_FALSE(200, "{\"paidReady\":false,\"readyFeatures\":" + ALL + "}"),
        STRING_TRUE(200, "{\"paidReady\":\"true\",\"readyFeatures\":" + ALL + "}"),
        LOWERCASE(200, "{\"paidReady\":true,\"readyFeatures\":[\"routine\",\"diet\",\"workout\",\"supplement\"]}"),
        NO_FEATURES(200, "{\"paidReady\":true,\"readyFeatures\":[]}"), MALFORMED(200, "{\"paidReady\":true,"),
        EMPTY(200, ""), MISSING(200, null), TIMEOUT(0, null), UNREACHABLE(0, null);

        private final int status;
        private final String body;

        Refusal(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private UserRepository users;
    @Autowired
    private AiClient aiClient;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;
    @MockitoBean
    private AiBudgetService budget;
    @MockitoBean
    private AiQualityHook quality;

    private final List<MockClientHttpRequest> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> createdUsers = new ArrayList<>();
    private int readinessStatus = 200;
    private String readinessBody = READY;
    private IOException readinessFailure;
    /** member 의 크레딧을 내는 트레이너 */
    private String coach;
    private UserProfileEntity member;

    static Stream<Arguments> everyRouteAndRefusal() {
        return Stream.of(Route.values())
            .flatMap(route -> Stream.of(Refusal.values()).map(refusal -> Arguments.of(route, refusal)));
    }

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM ai_request_limits");
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call -> {
            URI uri = call.getArgument(0);
            boolean asking = uri.getPath().endsWith("/paid-readiness");
            var request = new MockClientHttpRequest(call.getArgument(1, HttpMethod.class), uri) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    sent.add(this);
                    if (asking && readinessFailure != null) {
                        throw readinessFailure;
                    }
                    return super.executeInternal();
                }
            };
            var response = asking
                ? new MockClientHttpResponse(readinessBody.getBytes(StandardCharsets.UTF_8), readinessStatus)
                : new MockClientHttpResponse(answer(uri.getPath()).getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            if (asking && readinessStatus == 302) {
                response.getHeaders().setLocation(URI.create("http://" + HOST + "/elsewhere"));
            }
            request.setResponse(response);
            return request;
        });
        when(budget.reserve(anyString(), anyString(), anyString(), anyString()))
            .thenReturn(new BudgetHold(RESERVATION, "synthetic-model", 32768, 1536));
        coach = user("TRAINER").getUserId();
        CreditFixture.fund(jdbc, coach, 1000);
        member = user("MEMBER");
        CreditFixture.connect(jdbc, coach, member.getUserId());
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
    void aReadyHostIsAskedOnceAndThenGetsExactlyOnePaidRequest(Route route, CapturedOutput output) throws Exception {
        // 이 기능 하나만 준비돼도 충분하다. 식단까지 함께 뽑는 parse-log 도 모델 호출은 WORKOUT 하나다.
        readinessBody = "{\"paidReady\":true,\"readyFeatures\":[\"" + route.feature + "\"]}";

        call(route, member).andExpect(status().isOk());

        assertThat(lines()).containsExactly(ASK, "POST /api/ai" + route.upstream);
        MockClientHttpRequest asked = sent.getFirst();
        assertThat(asked.getURI()).isEqualTo(URI.create("http://" + HOST + "/internal/ai/paid-readiness"));
        assertThat(asked.getHeaders().get("X-FitCore-Internal-Token")).containsExactly(TOKEN);
        assertThat(asked.getHeaders().headerNames()).noneMatch(name -> name.contains("Reservation")
            || name.contains("Model") || name.contains("Max-") || name.equalsIgnoreCase("Authorization"));
        assertThat(asked.getBodyAsString()).isEmpty();

        MockClientHttpRequest paid = sent.getLast();
        assertThat(paid.getHeaders().get("X-Fitcore-Internal-Token")).containsExactly(TOKEN);
        assertThat(paid.getHeaders().get("X-Fitcore-Reservation-Id")).containsExactly(RESERVATION);
        verify(budget).reserve(anyString(), eq("MEMBER"), eq(route.feature), eq(coach));
        verify(quality).recordCall(eq(member.getUserId()), any(), any(), any(), anyLong());
        assertThat(counted("ACCOUNT:" + member.getUserId())).isEqualTo(1);
        assertThat(counted("GLOBAL")).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(TOKEN, HOST);
    }

    @ParameterizedTest
    @MethodSource("everyRouteAndRefusal")
    void anythingElseIsRefusedBeforeEveryCountReservationAndRecord(Route route, Refusal refusal,
                                                                    CapturedOutput output) throws Exception {
        refuse(refusal, route);

        call(route, member).andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(header().doesNotExist("Retry-After"))
            .andExpect(jsonPath("$.status").value(503))
            .andExpect(jsonPath("$.error").value("SERVICE_UNAVAILABLE"))
            .andExpect(jsonPath("$.code").value("AI_NOT_READY"))
            .andExpect(jsonPath("$.message").isNotEmpty())
            .andExpect(jsonPath("$.length()").value(5)); // contract.md 의 다섯 칸이 전부다. 이유나 주소를 덧붙이지 않는다.

        assertThat(lines()).containsExactly(ASK);
        assertNothingWasSpentOrRecorded();
        assertThat(output.getAll()).doesNotContain(TOKEN, HOST);
    }

    /** 역할, 옛 관리자 권한, 요청에 적은 값 어느 것으로도 건너뛸 수 없다. */
    @ParameterizedTest
    @EnumSource(Route.class)
    void noRoleOrHeaderSkipsTheCheck(Route route) throws Exception {
        refuse(Refusal.LEGACY_HOST, route);
        for (String role : List.of("MEMBER", "TRAINER", "ADMIN")) {
            UserProfileEntity caller = user(role);
            jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", caller.getUserId());
            mockMvc.perform(post(route.path).header(JwtFilter.AUTHORIZATION_HEADER, bearer(caller))
                    .header("X-Fitcore-Internal-Token", TOKEN).header("X-Fitcore-Reservation-Id", RESERVATION)
                    .header("X-Paid-Ready", "true").param("paidReady", "true")
                    .contentType(MediaType.APPLICATION_JSON).content(route.body))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AI_NOT_READY"));
        }

        assertThat(lines()).containsExactly(ASK, ASK, ASK);
        assertNothingWasSpentOrRecorded();
    }

    /** 거절된 요청이 분당 12건인 메모리 한도를 쓰면 준비된 뒤에도 429 가 된다. */
    @ParameterizedTest
    @EnumSource(Route.class)
    void refusedRequestsLeaveTheInMemoryLimitUntouched(Route route) throws Exception {
        refuse(Refusal.OVERLOADED, route);
        for (int i = 0; i < 13; i++) {
            call(route, member).andExpect(status().isServiceUnavailable());
        }
        sent.clear();
        readinessStatus = 200;
        readinessBody = READY;

        call(route, member).andExpect(status().isOk());

        assertThat(lines()).containsExactly(ASK, "POST /api/ai" + route.upstream);
        assertThat(counted("ACCOUNT:" + member.getUserId())).isEqualTo(1);
    }

    /** 본문이 비면 컨트롤러는 AI 를 부르지 않고 기본 답변을 200 으로 준다. 준비되지 않았을 때는 그것도 나가면 안 된다. */
    @Test
    void notEvenTheEmptyQuestionFallbackIsServed() throws Exception {
        refuse(Refusal.PAID_FALSE, Route.SUPPLEMENT_CHAT);
        mockMvc.perform(post("/api/ai/supplement-chat").header(JwtFilter.AUTHORIZATION_HEADER, bearer(member))
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AI_NOT_READY"));
        assertNothingWasSpentOrRecorded();
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void accountsThatCannotUseAiNeverReachTheHost(Route route) throws Exception {
        mockMvc.perform(post(route.path).contentType(MediaType.APPLICATION_JSON).content(route.body))
            .andExpect(status().isUnauthorized());
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", member.getUserId());
        mockMvc.perform(post(route.path).with(authentication(login(member))).contentType(MediaType.APPLICATION_JSON)
                .content(route.body))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AI_APPROVAL_REQUIRED"));

        assertThat(sent).isEmpty();
        assertNothingWasSpentOrRecorded();
    }

    @Test
    void callsThatSkipTheRoutesAreCheckedJustBeforeTheReservation() {
        SecurityContextHolder.getContext().setAuthentication(login(member));
        AiRoutineRequest request = AiRoutineRequest.builder().timeAvailableMin(30).build();
        refuse(Refusal.FORBIDDEN, Route.GENERATE_ROUTINE);

        assertThatThrownBy(() -> aiClient.generateRoutine(request, null)).isInstanceOfSatisfying(PaidAiException.class,
            e -> assertThat(e.getCode()).isEqualTo("AI_NOT_READY"));
        assertThat(lines()).containsExactly(ASK);
        assertNothingWasSpentOrRecorded();

        readinessStatus = 200;
        aiClient.generateRoutine(request, null);
        assertThat(lines()).containsExactly(ASK, ASK, "POST /api/ai/generate-routine");
    }

    /** 새 POST 경로가 생기면 컨트롤러 앞의 확인에서 빠지지 않게 한다. */
    @Test
    void everyGuardedPostRouteIsKnown() {
        List<String> guarded = mappings.getHandlerMethods().keySet().stream()
            .filter(info -> info.getMethodsCondition().getMethods().contains(RequestMethod.POST))
            .flatMap(info -> info.getPatternValues().stream())
            .filter(path -> path.startsWith("/api/ai/") || path.equals("/api/routines/generate")).toList();

        assertThat(guarded).hasSize(6).allSatisfy(path -> assertThat(PaidAiRoute.inbound(path)).as(path).isPresent());
        assertThat(PaidAiRoute.inbound("/api/routines/drafts/manual")).isEmpty();
        assertThat(PaidAiRoute.inbound(null)).isEmpty();
    }

    @Test
    void localSpeechAndHealthWorkWithoutAskingEvenWhenTheHostIsNotReady() throws Exception {
        refuse(Refusal.LEGACY_HOST, Route.PARSE_LOG);
        byte[] webm = {0x1a, 0x45, (byte) 0xdf, (byte) 0xa3, (byte) 0x87, 0x42, (byte) 0x82, (byte) 0x84, 'w', 'e', 'b',
            'm'};

        mockMvc.perform(multipart("/api/ai/stt").file(new MockMultipartFile("audio_file", "a.webm", "audio/webm", webm))
            .header(JwtFilter.AUTHORIZATION_HEADER, bearer(member))).andExpect(status().isOk());
        mockMvc.perform(get("/api/ai/health")).andExpect(status().isOk()).andExpect(jsonPath("$.ai").value("up"))
            .andExpect(jsonPath("$.paidReady").doesNotHaveJsonPath());

        assertThat(lines()).containsExactly("POST /api/ai/stt", "GET /api/ai/health");
    }

    // ---------------------------------------------------------------- GET /api/v1/ai/readiness

    @Test
    void readinessTellsASignedInMemberExactlyWhatIsReady() throws Exception {
        readinessBody = "{\"paidReady\":true,\"readyFeatures\":[\"SUPPLEMENT\",\"IMAGE\",\"secret-model\",\"DIET\"],"
            + "\"host\":\"" + HOST + "\"}";

        readiness(member).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(content().string("{\"paidReady\":true,\"readyFeatures\":[\"DIET\",\"SUPPLEMENT\"]}"));

        assertThat(lines()).containsExactly(ASK);
        assertNothingWasSpentOrRecorded();
    }

    @ParameterizedTest
    @EnumSource(value = Refusal.class, names = "MISSING", mode = EnumSource.Mode.EXCLUDE)
    void readinessGivesNoReasonWhenItCannotConfirm(Refusal refusal) throws Exception {
        refuse(refusal, Route.PARSE_DIET);

        readiness(member).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(content().string(NOT_READY));

        assertThat(lines()).containsExactly(ASK);
    }

    @Test
    void readinessIsClosedToAnonymousAndSuspendedAccounts() throws Exception {
        mockMvc.perform(get("/api/v1/ai/readiness")).andExpect(status().isUnauthorized());
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?", member.getUserId());
        readiness(member).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/ai/readiness").with(authentication(login(member))))
            .andExpect(status().isForbidden());

        assertThat(sent).isEmpty();
    }

    private void refuse(Refusal refusal, Route route) {
        readinessStatus = refusal.status == 0 ? 200 : refusal.status;
        readinessBody = refusal.body == null ? "{\"paidReady\":true,\"readyFeatures\":"
            + ALL.replace("\"" + route.feature + "\"", "\"IMAGE\"") + "}" : refusal.body;
        readinessFailure = switch (refusal) {
            case TIMEOUT -> new SocketTimeoutException("http://" + HOST + " read");
            case UNREACHABLE -> new ConnectException("http://" + HOST + " refused");
            default -> null;
        };
    }

    private void assertNothingWasSpentOrRecorded() {
        for (String table : List.of("ai_request_limits", "ai_budget_cycles", "ai_budget_reservations",
            "ai_dispatch_claims", "trainer_credit_charges", "routine_drafts")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).as(table).isZero();
        }
        verifyNoInteractions(budget, quality);
    }

    private List<String> lines() {
        return sent.stream().map(request -> request.getMethod() + " " + request.getURI().getPath()).toList();
    }

    private ResultActions call(Route route, UserProfileEntity user) throws Exception {
        return mockMvc.perform(post(route.path).header(JwtFilter.AUTHORIZATION_HEADER, bearer(user))
            .contentType(MediaType.APPLICATION_JSON).content(route.body));
    }

    private ResultActions readiness(UserProfileEntity user) throws Exception {
        return mockMvc.perform(get("/api/v1/ai/readiness").header(JwtFilter.AUTHORIZATION_HEADER, bearer(user)));
    }

    private int counted(String bucket) {
        return jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = ?",
            Integer.class, bucket).stream().mapToInt(Integer::intValue).sum();
    }

    private static String answer(String path) {
        return switch (path.substring(path.lastIndexOf('/'))) {
            case "/supplement-chat" -> "{\"answer\":\"ok\",\"sources\":[]}";
            case "/parse-log" -> "{\"diet_logs\":[],\"overall_summary\":\"ok\"}";
            case "/parse-diet" -> "{\"items\":[]}";
            case "/stt" -> "{\"text\":\"ok\",\"status\":\"success\"}";
            case "/health" -> "{\"ai\":\"up\",\"llm\":\"up\"}";
            case "/generate-routine" -> "{}"; // 저장까지 가도록 카탈로그 기본 루틴을 쓴다.
            default -> throw new AssertionError("unexpected path");
        };
    }

    private String bearer(UserProfileEntity user) {
        return "Bearer " + tokenProvider.createToken(login(user), null);
    }

    private static UsernamePasswordAuthenticationToken login(UserProfileEntity user) {
        return new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private UserProfileEntity user(String accountRole) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        createdUsers.add(user.getUserId());
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", accountRole, user.getUserId());
        return user;
    }
}
