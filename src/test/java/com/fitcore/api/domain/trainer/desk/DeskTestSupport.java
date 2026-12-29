package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.trainer.link.service.TrainerLinkService;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 트레이너 둘과 회원 셋으로 데스크 API 를 실제 보안 필터, 역할·승인·동의 판단, V52 스키마와 함께 확인한다. 모두 합성 자료다.
 * 회원마다 트레이너는 한 명이다 (V38). memberA 와 memberB 는 trainerA 의 회원이고 memberC 는 trainerB 의 회원이다.
 *
 * <p>H2 는 InnoDB 의 공유 잠금과 교착을 재현하지 않는다. 기본 격리 수준만은 MariaDB 처럼 REPEATABLE READ 로 맞춘다. H2
 * 기본값에서는 쓰기의 READ_COMMITTED 를 빠뜨려도 경합 테스트가 통과한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000",
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
abstract class DeskTestSupport {
    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    static final String DESK = "/api/trainer/desk";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    TokenProvider tokens;
    @Autowired
    UserRepository users;
    @Autowired
    TrainerLinkService linkService;
    @Autowired
    PrivacyConsentService privacy;
    @Autowired
    RoutineDraftRepository drafts;
    @Autowired
    RoutineFinalRepository finals;
    @Autowired
    PtAppointmentService calendar;
    @Autowired
    PtSessionService sessions;
    @Autowired
    DeskOverviewService overviewService;
    @Autowired
    DeskSeriesService seriesService;

    final ObjectMapper json = new ObjectMapper();
    final LocalDate today = LocalDate.now(KST);

    String trainerA;
    String trainerB;
    String memberA;
    String memberB;
    String memberC;
    /** 트레이너와 회원 순서. linkAB 는 trainerA 와 memberB 의 연결이다. */
    String linkAA;
    String linkAB;
    String linkBC;

    enum Revocation { DISCONNECTED, TRAINER_SUSPENDED, SERVICE_WITHDRAWN }

    @BeforeEach
    void people() throws Exception {
        trainerA = user("TRAINER", "코치A");
        trainerB = user("TRAINER", "코치B");
        memberA = user("MEMBER", "민지");
        memberB = user("MEMBER", "민지");
        memberC = user("MEMBER", "민지");
        linkAA = connect(trainerA, memberA);
        linkAB = connect(trainerA, memberB);
        linkBC = connect(trainerB, memberC);
    }

    @AfterEach
    void restoreClocks() {
        clocks(Clock.system(KST));
    }

    // ---- 준비 ----

    /** 토큰, 연결, 동의는 실제 시계를 그대로 쓴다. */
    void at(LocalDateTime kst) {
        clocks(Clock.fixed(kst.atZone(KST).toInstant(), KST));
    }

    private void clocks(Clock clock) {
        for (Object service : List.of(calendar, sessions, overviewService, seriesService)) {
            ReflectionTestUtils.setField(service, "clock", clock);
        }
    }

    String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").name("SECRET name").nickname(nickname).build()).getUserId();
        setAccount(userId, role, "ACTIVE");
        if ("TRAINER".equals(role)) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else if ("MEMBER".equals(role)) {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    void setAccount(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    String connect(String trainer, String member) throws Exception {
        String code = ok(send(trainer, post("/api/trainer/members/code"), ""), 200).path("code").asText();
        String application = ok(send(member, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
        return ok(send(trainer, post("/api/trainer/members/{id}/approve", application), ""), 200).path("linkId").asText();
    }

    /** linkAA 를 끝낸다. */
    void revoke(Revocation revocation) {
        switch (revocation) {
            case DISCONNECTED -> disconnect(memberA, linkAA);
            case TRAINER_SUSPENDED -> setAccount(trainerA, "TRAINER", "BANNED");
            case SERVICE_WITHDRAWN -> privacy.withdraw(memberA, ConsentPurpose.SERVICE);
        }
    }

    void disconnect(String userId, String linkId) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), null), null, List.of()));
        try {
            linkService.disconnect(linkId);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 회원에게 가면 안 되는 값에는 모두 SECRET 이 들어 있고, 무게는 97.5 다. */
    String routine(String ownerId, String exerciseName) {
        Prescription set = new Prescription();
        set.setSetIndex(1);
        set.setSetType("working");
        set.setTargetReps(8);
        set.setTargetWeightKg(new BigDecimal("97.5"));
        set.setTargetRestSec(120);

        RoutineBlock block = new RoutineBlock();
        block.setOrder(1);
        block.setExerciseId("30");
        block.setExerciseName(exerciseName);
        block.setPrimaryMuscles(List.of("chest"));
        block.setEquipmentType("BARBELL");
        block.setDefaultRestSec(120);
        block.setPrescription(List.of(set));
        block.setExerciseRationale("SECRET knee history");
        block.setSubstitutionCandidates(List.of());

        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setGenerationStatus(GenerationStatus.success);
        payload.setStatusReasonCode(StatusReasonCode.none);
        payload.setSummaryTitle("SECRET title");
        payload.setTotalEstimatedTime(45);
        payload.setRationaleSummary(List.of("SECRET rationale"));
        payload.setWarnings(List.of("SECRET warning"));
        payload.setRoutineBlocks(List.of(block));

        RoutineDraftEntity draft = drafts.save(RoutineDraftEntity.builder()
            .userId(ownerId).sourceProfileVersion(1).targetSplitLabel("SECRET split")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none).isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of()).build());
        return finals.save(RoutineFinalEntity.builder()
            .routineDraft(draft).userId(ownerId).targetWorkoutDate(today).targetSplitLabel("SECRET split")
            .finalRoutinePayload(payload).acceptedWithoutEdits(false).userEditSummary(List.of("SECRET edit"))
            .savedAt(LocalDateTime.now()).build()).getId();
    }

    // ---- PT 의 기존 API ----

    JsonNode propose(String trainer, String link, LocalDate date, String start, String end) throws Exception {
        return ok(proposal(trainer, link, date, start, end), 201);
    }

    MockHttpServletResponse proposal(String trainer, String link, LocalDate date, String start, String end)
        throws Exception {
        return send(trainer, post("/api/trainer/pt/links/{link}/appointments", link),
            "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(date, start, end));
    }

    JsonNode decide(String userId, JsonNode lesson, String action) throws Exception {
        return ok(send(userId, post("/api/trainer/pt/links/{link}/appointments/{id}/{action}",
            lesson.path("linkId").asText(), lesson.path("id").asText(), action), version(lesson)), 200);
    }

    JsonNode confirmed(String trainer, String member, String link, LocalDate date, String start, String end)
        throws Exception {
        return decide(member, propose(trainer, link, date, start, end), "accept");
    }

    JsonNode overview(String trainer, LocalDate from, LocalDate to) throws Exception {
        return ok(send(trainer, get(DESK).param("from", from.toString()).param("to", to.toString()), ""), 200);
    }

    // ---- 확인 ----

    static String version(JsonNode seen) {
        return "{\"version\":" + seen.path("version").asText() + "}";
    }

    int count(String table, String column, String value) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?",
            Integer.class, value);
        return count == null ? 0 : count;
    }

    static List<String> values(JsonNode items, String field) {
        List<String> values = new ArrayList<>();
        items.forEach(item -> values.add(item.path(field).asText()));
        return values;
    }

    /** 거부 응답은 이유가 되는 사람이나 내용을 담지 않는다. */
    void refused(MockHttpServletResponse response, int status, String code) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(text(response)).contains("\"code\":\"" + code + "\"").doesNotContain("SECRET", "@fitcore.test",
            trainerA, trainerB, memberA, memberB, memberC, linkAA, linkAB, linkBC);
    }

    /**
     * 커밋하지 않은 철회와 만난 쓰기는 모두 기다렸다가 404 를 받아야 한다.
     */
    void refusedAfterUncommitted(Revocation revocation, List<Callable<MockHttpServletResponse>> writes) throws Exception {
        List<Future<MockHttpServletResponse>> late = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(writes.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                revoke(revocation);
                writes.forEach(write -> late.add(pool.submit(write)));
                pause();
                assertThat(late).as("철회가 끝나기 전에 끝난 쓰기가 없어야 한다").noneMatch(Future::isDone);
            });
            for (Future<MockHttpServletResponse> write : late) {
                refused(write.get(10, TimeUnit.SECONDS), 404, "DESK_NOT_FOUND");
            }
        }
    }

    /** 잠그지 않는 쓰기라면 끝나고도 남을 시간. H2 의 잠금 대기 한도보다는 짧아야 한다. */
    private static void pause() {
        try {
            Thread.sleep(400);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static List<MockHttpServletResponse> race(List<Callable<MockHttpServletResponse>> calls) throws Exception {
        CyclicBarrier start = new CyclicBarrier(calls.size());
        List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            for (Callable<MockHttpServletResponse> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
        }
        List<MockHttpServletResponse> responses = new ArrayList<>();
        for (Future<MockHttpServletResponse> future : futures) {
            MockHttpServletResponse response = future.get();
            // 잠금 실패도 409 라서, 실제로 보고 내린 답인지 구분한다.
            assertThat(text(response)).doesNotContain("_BUSY");
            responses.add(response);
        }
        return responses;
    }

    // ---- HTTP ----

    MockHttpServletResponse send(String userId, MockHttpServletRequestBuilder request, String body) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }

    JsonNode ok(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return json.readTree(response.getContentAsByteArray());
    }

    static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    static String uuid() {
        return UUID.randomUUID().toString();
    }
}
