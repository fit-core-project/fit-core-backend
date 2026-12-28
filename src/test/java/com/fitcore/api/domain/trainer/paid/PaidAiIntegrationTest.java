package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;

/**
 * 실제 보안 필터, 컨트롤러, aiRestClient 빈, H2 를 쓰고 네트워크 전송만 가짜로 바꾼다.
 * 여러 연결에서 커밋해야 하므로 테스트 트랜잭션을 쓰지 않고 직접 정리한다.
 */
@SpringBootTest(properties = {
    "FITCORE_AI_INTERNAL_TOKEN=" + PaidAiIntegrationTest.TOKEN,
    "ai.paid.account-per-day=3", "ai.paid.trainer-per-day=4", "ai.paid.global-per-day=1000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class PaidAiIntegrationTest {
    static final String TOKEN = "synthetic-internal-token-0123456789";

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

    /** 백엔드에서 AI 서버를 부르는 모든 공개 경로. */
    private enum Route {
        SUPPLEMENT("/api/ai/supplement-chat", "/supplement-chat", "{\"question\":\"magnesium\"}"),
        EXERCISE_LOG("/api/ai/parse-log", "/parse-log", "{\"text\":\"bench 3x10\"}"),
        DIET("/api/ai/parse-diet", "/parse-diet", "{\"text\":\"rice\"}"),
        STT("/api/ai/stt", "/stt", null),
        LEGACY_GENERATE("/api/ai/generate-routine", "/generate-routine",
            "{\"timeAvailableMin\":45,\"targetMuscles\":[\"chest\"],\"equipment\":[],\"painAreas\":[],\"domsData\":{}}"),
        GENERATE("/api/routines/generate", "/generate-routine",
            "{\"targetSplitLabel\":\"push\",\"targetMuscles\":[\"chest\"],\"readinessLevel\":\"normal\","
                + "\"timeAvailableMin\":60,\"goal\":\"hypertrophy\"}");

        private final String path;
        private final String upstream;
        private final String body;

        Route(String path, String upstream, String body) {
            this.path = path;
            this.upstream = upstream;
            this.body = body;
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
    private TrainerMemberships memberships;
    @MockitoBean
    private HttpComponentsClientHttpRequestFactory aiRequestFactory;

    private final List<MockClientHttpRequest> sent = Collections.synchronizedList(new ArrayList<>());
    private final List<String> createdUsers = new ArrayList<>();
    private HttpStatus upstreamStatus = HttpStatus.OK;

    private UserProfileEntity member;
    private String trainer;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM ai_request_limits");
        when(aiRequestFactory.createRequest(any(), any())).thenAnswer(call -> {
            URI uri = call.getArgument(0);
            HttpMethod method = call.getArgument(1);
            var response = new MockClientHttpResponse(
                upstreamBody(uri.getPath()).getBytes(StandardCharsets.UTF_8), upstreamStatus);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            var request = new MockClientHttpRequest(method, uri);
            request.setResponse(response);
            sent.add(request);
            return request;
        });
        member = user("MEMBER");
        trainer = user("TRAINER").getUserId();
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM ai_request_limits");
        for (String userId : createdUsers) {
            jdbc.update("DELETE FROM routine_drafts WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM user_profiles WHERE user_id = ?", userId);
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void unapprovedMemberCannotReachAnyPaidRoute(Route route) throws Exception {
        call(route, member).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("AI_APPROVAL_REQUIRED"));

        assertNothingSentOrCounted();
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void approvedMemberSendsOneCountedRequestWithTheInternalHeader(Route route, CapturedOutput output)
        throws Exception {
        approve(member, trainer);

        call(route, member).andExpect(status().isOk());

        assertThat(sent).hasSize(1);
        MockClientHttpRequest request = sent.getFirst();
        assertThat(request.getURI().getPath()).isEqualTo("/api/ai" + route.upstream);
        // 클라이언트가 보낸 같은 이름의 헤더는 쓰지 않는다.
        assertThat(request.getHeaders().get("X-Fitcore-Internal-Token")).containsExactly(TOKEN);
        assertThat(request.getBodyAsString()).isNotEmpty().doesNotContain(trainer, member.getEmail(), TOKEN);
        assertThat(reserved("GLOBAL")).isEqualTo(1);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
        assertThat(reserved("TRAINER:" + trainer)).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(TOKEN);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void exhaustedLimitIsReportedAndNeverDisguisedAsAFallback(Route route) throws Exception {
        approve(member, trainer);
        for (int i = 0; i < 3; i++) {
            assertThat(ledger.reserve(member.getUserId(), List.of(trainer))).isTrue();
        }

        call(route, member).andExpect(status().isTooManyRequests())
            .andExpect(header().exists("Retry-After"))
            .andExpect(jsonPath("$.code").value("AI_RATE_LIMIT"));

        assertThat(sent).isEmpty();
        assertThat(reserved("GLOBAL")).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRAINER", "ADMIN"})
    void otherRolesHaveNoBypassEvenWithAnApprovalRecord(String role) throws Exception {
        UserProfileEntity other = user(role);
        approve(other, trainer);

        call(Route.SUPPLEMENT, other).andExpect(status().isForbidden());

        assertNothingSentOrCounted();
    }

    @Test
    void legacyAdminAuthorityDoesNotReplaceAnApproval() throws Exception {
        jdbc.update("UPDATE user_profiles SET role = 'ROLE_ADMIN' WHERE user_id = ?", member.getUserId());

        call(Route.GENERATE, member).andExpect(status().isForbidden());

        assertNothingSentOrCounted();
    }

    @Test
    void approvalByADemotedTrainerStopsWorking() throws Exception {
        approve(member, trainer);
        jdbc.update("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?", trainer);

        call(Route.DIET, member).andExpect(status().isForbidden());

        assertNothingSentOrCounted();
    }

    @Test
    void revokedApprovalBlocksTheNextRequest() throws Exception {
        approve(member, trainer);
        call(Route.DIET, member).andExpect(status().isOk());

        when(memberships.approvedTrainerIds(member.getUserId())).thenReturn(List.of());
        call(Route.DIET, member).andExpect(status().isForbidden());

        assertThat(sent).hasSize(1);
        assertThat(reserved("GLOBAL")).isEqualTo(1);
    }

    @Test
    void callsThatSkipTheRoutesAreStillStoppedAtTheTransport() {
        AiRoutineRequest request = AiRoutineRequest.builder().timeAvailableMin(30).build();
        assertThatThrownBy(() -> aiClient.generateRoutine(request)).isInstanceOf(PaidAiException.class);

        // 로컬 데모 관리자와 같은 인증 정보
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            JwtFilter.DEMO_USER_ID, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertThatThrownBy(() -> aiClient.generateRoutine(request)).isInstanceOf(PaidAiException.class);

        assertNothingSentOrCounted();
    }

    @Test
    void unapprovedRequestsDoNotUseTheSharedInMemoryBudget() throws Exception {
        // AiRequestLimiter 의 기본 한도는 분당 12건이다. 먼저 걸렸다면 13번째부터 429 가 된다.
        for (int i = 0; i < 15; i++) {
            call(Route.SUPPLEMENT, member).andExpect(status().isForbidden());
        }
    }

    @Test
    void manualRecordsHistoryAndHealthStayOpenWithoutAnApproval() throws Exception {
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
        approve(member, trainer);
        upstreamStatus = HttpStatus.INTERNAL_SERVER_ERROR;

        call(Route.DIET, member).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("fallback"));

        assertThat(sent).hasSize(1);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
    }

    @Test
    void secondTrainerNeverAddsBudgetAndARefusalCountsNothing() {
        String second = user("TRAINER").getUserId();
        String busyMember = user("MEMBER").getUserId();
        String otherMember = user("MEMBER").getUserId();
        for (String someone : List.of(busyMember, busyMember, busyMember, otherMember)) {
            assertThat(ledger.reserve(someone, List.of(second))).isTrue();
        }

        // second 의 하루 한도 4 가 찼으므로 trainer 에 여유가 있어도 거부한다.
        assertThat(ledger.reserve(member.getUserId(), List.of(trainer, second))).isFalse();

        assertThat(reserved("GLOBAL")).isEqualTo(4);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isZero();
        assertThat(reserved("TRAINER:" + trainer)).isZero();
        assertThat(reserved("TRAINER:" + second)).isEqualTo(4);
    }

    @Test
    void parallelRequestsFromOneMemberCannotPassTheAccountCap() throws Exception {
        List<Callable<Boolean>> attempts = Collections.nCopies(12,
            () -> ledger.reserve(member.getUserId(), List.of(trainer)));

        assertThat(countAccepted(attempts)).isEqualTo(3);
        assertThat(reserved("GLOBAL")).isEqualTo(3);
        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(3);
        assertThat(reserved("TRAINER:" + trainer)).isEqualTo(3);
    }

    @Test
    void parallelRequestsFromDifferentMembersCannotPassTheGlobalCap() throws Exception {
        PaidAiLedger limited = new PaidAiLedger(jdbc, transactionManager, 10, 10, 2, Clock.systemUTC());
        List<Callable<Boolean>> attempts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String someone = user("MEMBER").getUserId();
            String theirTrainer = user("TRAINER").getUserId();
            attempts.add(() -> limited.reserve(someone, List.of(theirTrainer)));
        }

        assertThat(countAccepted(attempts)).isEqualTo(2);
        assertThat(reserved("GLOBAL")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(reserved_calls) FROM ai_request_limits"
            + " WHERE bucket_key LIKE 'ACCOUNT:%'", Integer.class)).isEqualTo(2);
    }

    @Test
    void callerRollbackDoesNotGiveTheReservationBack() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(ledger.reserve(member.getUserId(), List.of(trainer))).isTrue();
            status.setRollbackOnly();
        });

        assertThat(reserved("ACCOUNT:" + member.getUserId())).isEqualTo(1);
    }

    @Test
    void limitsResetAtMidnightInKoreaAndOldRowsAreRemoved() {
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, reserved_calls)"
            + " VALUES ('GLOBAL', '2026-11-01', 9)");
        PaidAiLedger lastMinute = ledgerAt("2026-12-28T14:59:00Z");
        assertThat(lastMinute.reserve(member.getUserId(), List.of(trainer))).isTrue();
        assertThat(lastMinute.reserve(member.getUserId(), List.of(trainer))).isFalse();
        assertThat(lastMinute.secondsUntilReset()).isEqualTo(60);

        assertThat(ledgerAt("2026-12-28T15:00:00Z").reserve(member.getUserId(), List.of(trainer))).isTrue();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_request_limits WHERE usage_date = '2026-11-01'",
            Integer.class)).isZero();
    }

    private PaidAiLedger ledgerAt(String instant) {
        return new PaidAiLedger(jdbc, transactionManager, 1, 10, 10,
            Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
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
        String bearer = bearer(user);
        if (route == Route.STT) {
            return mockMvc.perform(multipart(route.path)
                .file(new MockMultipartFile("audio_file", "a.webm", "audio/webm", WEBM))
                .header(JwtFilter.AUTHORIZATION_HEADER, bearer)
                .header("X-Fitcore-Internal-Token", "forged-by-client"));
        }
        return mockMvc.perform(post(route.path)
            .header(JwtFilter.AUTHORIZATION_HEADER, bearer)
            .header("X-Fitcore-Internal-Token", "forged-by-client")
            .contentType(MediaType.APPLICATION_JSON).content(route.body));
    }

    private String bearer(UserProfileEntity user) {
        return "Bearer " + tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))), null);
    }

    private UserProfileEntity user(String accountRole) {
        UserProfileEntity user = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build());
        createdUsers.add(user.getUserId());
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", accountRole, user.getUserId());
        return user;
    }

    private void approve(UserProfileEntity user, String trainerId) {
        when(memberships.approvedTrainerIds(user.getUserId())).thenReturn(List.of(trainerId));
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
