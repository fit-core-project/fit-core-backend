package com.fitcore.api.domain.trainer.inquiry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachToolResult.Row;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 역할, 연결, 동의, 공유 철회, 샌드박스를 실제 빈과 H2 로 확인한다. 설정은 CoachInquiryTest 와 같아 스프링 컨텍스트를 함께
 * 쓴다. 시계는 KST 2026-12-30(수), 모두 합성 자료다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoachHealthToolsAccessTest {
    private static final String CONSENTS = "/api/trainer/privacy/consents/";
    private static final String SHARES = "/api/trainer/shares";
    private static final String SECRET = "SECRET-합성메모";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerConsent consent;
    @Autowired
    private TrainerShareService shares;
    @Autowired
    private CoachInquiryService inquiries;
    @Autowired
    private CoachHealthTools tools;
    @MockitoBean
    private PtScheduleReader pt;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;

    @BeforeEach
    void setUp() throws Exception {
        setClock(tools);
        setClock(inquiries);
        trainer = trainer();
        member = member();
        link = connect(trainer, member);
    }

    // ---------------------------------------------------------------- 공유한 것만

    @Test
    void onlySharedRecordsAreReadAndNothingElseLeaks() throws Exception {
        String shared = bench("2026-12-21", "82.50");
        String shareId = share("WORKOUT", shared);
        String unshared = bench("2026-12-22", "133.00");
        share("DIET", diet("2026-12-28", "41.5"));
        diet("2026-12-28", "77.7");

        CoachToolResult bench = ask("BENCH_TREND");
        CoachToolResult protein = ask("PROTEIN_GOAL");

        assertThat(bench.rows()).containsExactly(new Row("최근 기록 (2026-12-21)", "82.5kg × 5회"),
            new Row("최고 기록 (2026-12-21)", "82.5kg × 5회"), new Row("비교한 날", "1일"));
        assertThat(protein.rows()).containsExactly(new Row("2026-12-28", "41.5g (식단 1개)"));
        for (CoachToolResult answer : List.of(bench, protein, ask("PLATEAU"), ask("BODY_TREND"),
            tools.answer(trainer, link, "CALORIE_DEFICIT", "THIS_WEEK"))) {
            assertThat(answer.toString()).doesNotContain("133", "77.7", "2026-12-22", "SECRET", "합성회원", trainer, member,
                link, shareId, shared, unshared);
            assertThat(answer.sources()).isNotEmpty()
                .allSatisfy(source -> assertThat(source.path()).startsWith("/").doesNotStartWith("//"));
        }
    }

    /** 체성분과 단백질 목표는 공유 고지에 없다. DB 에 있어도 값은 물론 있다는 사실도 드러나지 않는다. */
    @Test
    void bodyCompositionAndTheProteinGoalStayPrivateEvenWhenRecorded() throws Exception {
        share("DIET", diet("2026-12-28", "41.5"));
        CoachToolResult body = ask("BODY_TREND");
        CoachToolResult protein = ask("PROTEIN_GOAL");

        jdbc.update("UPDATE user_profiles SET body_weight_kg = 71.3, body_fat_pct = 18.9, body_composition_snapshot = ?"
            + " WHERE user_id = ?", "[{\"measuredAt\":\"2026-12-01\",\"inBodyScore\":74,\"bodyWeightKg\":71.3},"
            + "{\"measuredAt\":\"2026-12-20\",\"inBodyScore\":78,\"bodyWeightKg\":70.1}]", member);
        jdbc.update("INSERT INTO nutrition_targets (id, user_id, kcal_goal, protein_g_min) VALUES (?, ?, 2345, 163.5)",
            UUID.randomUUID().toString(), member);

        assertThat(ask("BODY_TREND")).isEqualTo(body);
        assertThat(ask("PROTEIN_GOAL")).isEqualTo(protein);
        assertThat(body.answer()).contains("공유하는 항목에 없어");
        assertThat(body.rows()).isEmpty();
    }

    /** 일부 식단만 공유했을 때 실제 서비스가 적자를 지어내지 않는다. */
    @Test
    void sharedMealsNeverBecomeADeficit() throws Exception {
        share("DIET", diet("2026-12-28", "41.5"));
        CoachToolResult answer = tools.answer(trainer, link, "CALORIE_DEFICIT", "THIS_WEEK");
        assertThat(answer.answer()).contains("계산할 수 없어요").doesNotContain("777", "kcal");
        assertThat(answer.rows()).isEmpty();
    }

    // ---------------------------------------------------------------- 권한

    @ParameterizedTest
    @ValueSource(strings = {"BENCH_TREND", "PLATEAU", "CALORIE_DEFICIT", "PROTEIN_GOAL", "BODY_TREND"})
    void onlyTheTrainerOfTheLinkMayAsk(String topic) throws Exception {
        share("WORKOUT", bench("2026-12-21", "80"));
        String stranger = trainer();

        assertDenied(() -> tools.answer(stranger, link, topic, "THIS_WEEK"));
        for (String unknown : new String[] {null, "", "not-a-link", link.toUpperCase(), UUID.randomUUID().toString()}) {
            assertDenied(() -> tools.answer(trainer, unknown, topic, "THIS_WEEK"));
        }
        for (String caller : new String[] {member, null, JwtFilter.DEMO_USER_ID}) {
            assertThatThrownBy(() -> tools.answer(caller, link, topic, "THIS_WEEK"))
                .isInstanceOf(AccountAccessException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BENCH_TREND", "PLATEAU", "CALORIE_DEFICIT", "PROTEIN_GOAL", "BODY_TREND"})
    void everyLostPermissionClosesEveryTopicAndIsNotRevived(String topic) throws Exception {
        share("WORKOUT", bench("2026-12-21", "80"));
        ok(member, delete(CONSENTS + "SENSITIVE"));
        assertDenied(() -> tools.answer(trainer, link, topic, "THIS_WEEK"));

        agree(member, ConsentPurpose.SENSITIVE);
        assertThat(ask("BENCH_TREND").rows()).isEmpty();

        account(trainer, "TRAINER", "BANNED");
        assertThatThrownBy(() -> tools.answer(trainer, link, topic, "THIS_WEEK")).isInstanceOf(AccountAccessException.class);
        account(trainer, "TRAINER", "ACTIVE");
        assertDenied(() -> tools.answer(trainer, link, topic, "THIS_WEEK"));
    }

    /** 샌드박스의 연결은 그 안에서 유효하지만, 소유자가 연 샌드박스 요청이 아니면 이 도구는 답하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"BENCH_TREND", "BODY_TREND"})
    void sandboxAccountsAreRefusedEvenWithAnActiveLink(String topic) {
        String owner = UUID.randomUUID().toString();
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = 'TRAINER' WHERE user_id = ?", owner,
            trainer);
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = 'MEMBER_1' WHERE user_id = ?", owner,
            member);

        assertThat(links.active(link)).isTrue();
        assertDenied(() -> tools.answer(trainer, link, topic, "THIS_WEEK"));
    }

    // ---------------------------------------------------------------- 읽는 사이의 철회

    @Test
    void aShareStoppedWhileItIsBeingReadIsLeftOut() throws Exception {
        String stopped = share("WORKOUT", bench("2026-12-22", "133"));
        share("WORKOUT", bench("2026-12-21", "80"));

        CoachToolResult answer = racing(stopped, () -> call(member, delete(SHARES + "/" + stopped)))
            .answer(trainer, link, "BENCH_TREND", "THIS_MONTH");

        assertThat(answer.toString()).doesNotContain("133", "2026-12-22").contains("80kg");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISCONNECTED", "SENSITIVE_RENEWED", "TRAINER_DEMOTED"})
    void accessLostWhileReadingRefusesTheWholeAnswer(String change) throws Exception {
        String read = share("WORKOUT", bench("2026-12-21", "80"));
        CoachHealthTools racing = racing(read, () -> {
            switch (change) {
                case "DISCONNECTED" -> call(member, delete("/api/trainer/links/{id}", link));
                case "SENSITIVE_RENEWED" -> {
                    ok(member, delete(CONSENTS + "SENSITIVE"));
                    agree(member, ConsentPurpose.SENSITIVE);
                }
                default -> account(trainer, "MEMBER", "ACTIVE");
            }
        });

        assertThatThrownBy(() -> racing.answer(trainer, link, "BENCH_TREND", "THIS_MONTH"))
            .isInstanceOf(change.equals("TRAINER_DEMOTED") ? AccountAccessException.class : BusinessException.class);
    }

    // ---------------------------------------------------------------- 확인과 끼어들기

    private interface Action {
        void run() throws Exception;
    }

    private static void assertDenied(org.assertj.core.api.ThrowableAssert.ThrowingCallable question) {
        assertThatThrownBy(question).isInstanceOfSatisfying(BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    /** shareId 를 읽은 직후에 action 이 다른 요청으로 커밋된다. */
    private CoachHealthTools racing(String shareId, Action action) {
        TrainerShareService racing = mock(TrainerShareService.class, delegatesTo(shares));
        doAnswer(call -> {
            Object detail = shares.receivedOne(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            if (shareId.equals(call.getArgument(2))) {
                try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
                    pool.submit(() -> {
                        action.run();
                        return null;
                    }).get(10, TimeUnit.SECONDS);
                }
            }
            return detail;
        }).when(racing).receivedOne(anyString(), anyString(), anyString());
        CoachHealthTools built = new CoachHealthTools(access, links, consent, racing, inquiries, jdbc);
        setClock(built);
        return built;
    }

    private static void setClock(Object target) {
        ReflectionTestUtils.setField(target, "clock", Clock.fixed(LocalDateTime.parse("2026-12-30T12:00")
            .atZone(ZoneId.of("Asia/Seoul")).toInstant(), ZoneOffset.UTC));
    }

    private CoachToolResult ask(String topic) {
        return tools.answer(trainer, link, topic, "THIS_MONTH");
    }

    // ---------------------------------------------------------------- 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, nickname = '합성회원' WHERE user_id = ?", role, userId);
        return userId;
    }

    private String trainer() {
        String userId = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        return userId;
    }

    private String member() throws Exception {
        String userId = user("MEMBER");
        agree(userId, ConsentPurpose.SERVICE);
        agree(userId, ConsentPurpose.SENSITIVE);
        return userId;
    }

    private void account(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private void agree(String userId, ConsentPurpose purpose) throws Exception {
        ok(userId, put(CONSENTS + purpose).content("{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version())));
    }

    private String connect(String trainerId, String memberId) throws Exception {
        String code = ok(trainerId, post("/api/trainer/members/code")).path("code").asText();
        String applicationId = ok(memberId, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code))).path("applicationId").asText();
        return ok(trainerId, post("/api/trainer/members/{id}/approve", applicationId)).path("linkId").asText();
    }

    private String bench(String date, String weight) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, member, LocalDate.parse(date), SECRET, SECRET);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
                + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
                + " VALUES (?, ?, 1, '30', ?, 1, 'working', ?, 5, 90, ?)",
            UUID.randomUUID().toString(), id, SECRET, new java.math.BigDecimal(weight), SECRET);
        return id;
    }

    private String diet(String date, String protein) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, protein_g, source)"
                + " VALUES (?, ?, ?, 'lunch', ?, 777, ?, 'manual')", id, member, LocalDate.parse(date), SECRET,
            new java.math.BigDecimal(protein));
        return id;
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인. */
    private String share(String type, String itemId) throws Exception {
        String consentPath = SHARES + "/links/" + link + "/consent";
        String notice = ok(member, get(consentPath)).path("noticeVersion").asText();
        ok(member, put(consentPath).content("{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice)));
        String target = "\"linkId\":\"%s\",\"itemType\":\"%s\",\"itemId\":\"%s\"".formatted(link, type, itemId);
        String hash = ok(member, post(SHARES + "/preview").content("{" + target + "}")).path("previewHash").asText();
        return ok(member, post(SHARES).content("{" + target
            + ",\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(hash, notice)))
            .path("shareId").asText();
    }

    private JsonNode ok(String userId, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = call(userId, request);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)).andReturn().getResponse();
    }
}
