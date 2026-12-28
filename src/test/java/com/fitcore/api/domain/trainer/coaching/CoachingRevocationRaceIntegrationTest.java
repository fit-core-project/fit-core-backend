package com.fitcore.api.domain.trainer.coaching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.CreateRequest;
import com.fitcore.api.domain.trainer.share.ShareContract.PreviewRequest;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 철회가 아직 커밋되지 않은 순간에 도착한 쓰기. 첫 확인은 통과하지만 철회를 기다린 뒤 다시 확인해 404 로 끝나야 한다.
 * 승인, 연결, 공유, 동의와 그 철회는 실제 코드와 H2 를 쓴다. 로그인한 사용자는 흉내 내고, 역할·정원·정지는 SQL 로 넣는다.
 * 정지 SQL 은 AccountAccessStore.change 와 같은 계정 행을 잠근다. 모두 합성 자료다.
 *
 * <p>H2 는 InnoDB 의 인덱스 잠금과 교착을 재현하지 않는다. MariaDB 에서도 따로 돌려야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.sharing-enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class CoachingRevocationRaceIntegrationTest {
    private static final String KEPT = "철회 전에 쓴 글";
    private static final ThreadLocal<String> CURRENT_USER = new ThreadLocal<>();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private UserRepository users;
    @Autowired
    private RoutineDraftRepository drafts;
    @Autowired
    private RoutineFinalRepository finals;
    @Autowired
    private TrainerLinkService links;
    @Autowired
    private TrainerShareService shares;
    @Autowired
    private PrivacyConsentService privacy;
    @MockitoBean
    private SecurityUtils securityUtils;

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;
    private String link;
    private String share;

    /** 철회마다 잠그는 행이 다르다. 공유만 끝나면 일정은 계속 쓸 수 있다. */
    private enum Revocation {
        DISCONNECTED(true), TRAINER_SUSPENDED(true), SERVICE_WITHDRAWN(true),
        SHARE_REVOKED(false), SHARE_CONSENT_WITHDRAWN(false), SENSITIVE_WITHDRAWN(false);

        final boolean closesLink;

        Revocation(boolean closesLink) {
            this.closesLink = closesLink;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        when(securityUtils.getCurrentUserId()).thenAnswer(call -> CURRENT_USER.get());
        trainer = user("TRAINER");
        member = user("MEMBER");
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            privacy.grant(member, purpose, purpose.version());
        }
        link = approvedLink();
        share = sharedDiet();
    }

    @AfterEach
    void clearUser() {
        CURRENT_USER.remove();
    }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void aWriteThatMeetsAnUncommittedRevocationIsRefusedAndChangesNothing(Revocation revocation) throws Exception {
        String proposedCopy = acceptedCopy();
        String otherCopy = acceptedCopy();
        // 철회 전에는 열려 있다.
        String commentId = body(comment(KEPT), 201).path("commentId").asText();
        String scheduleId = body(propose(proposedCopy), 201).path("scheduleId").asText();
        int notices = notices();
        assertThat(notices).isEqualTo(2);

        List<Callable<MockHttpServletResponse>> writes = new ArrayList<>();
        writes.add(() -> comment("늦은 글"));
        writes.add(() -> erase(commentId));
        if (revocation.closesLink) {
            writes.add(() -> propose(otherCopy));
            writes.add(() -> accept(scheduleId));
        }

        List<Future<MockHttpServletResponse>> late = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(writes.size())) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                revoke(revocation);
                writes.forEach(write -> late.add(pool.submit(write)));
                pause();
                assertThat(late).as("철회가 끝나기 전에 끝난 쓰기가 없어야 한다").noneMatch(Future::isDone);
            });
            for (Future<MockHttpServletResponse> write : late) {
                assertThat(write.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(404);
            }
        }

        // 정지는 SQL 한 줄로 권한만 변경한다. 실제 서비스로 철회한 경로에서는 기존 본문과 알림도 사라진다.
        boolean statusOnly = revocation == Revocation.TRAINER_SUSPENDED;
        assertThat(jdbc.queryForList("SELECT body FROM trainer_coaching_comments WHERE link_id = ? AND body IS NOT NULL",
            String.class, link)).isEqualTo(statusOnly ? List.of(KEPT) : List.of());
        boolean clearedLink = revocation.closesLink && !statusOnly;
        assertThat(jdbc.queryForList("SELECT status FROM trainer_coaching_schedules WHERE link_id = ?",
            String.class, link)).isEqualTo(clearedLink ? List.of() : List.of("PROPOSED"));
        assertThat(notices()).isEqualTo(statusOnly ? notices : clearedLink ? 0 : 1);
        if (!revocation.closesLink) {
            assertThat(propose(otherCopy).getStatus()).isEqualTo(201);
        }
    }

    // ------------------------------------------------------------ 철회

    /** 부르는 쪽 트랜잭션에서 실행돼 커밋 전까지 잠금을 쥐고 있다. */
    private void revoke(Revocation revocation) {
        switch (revocation) {
            case DISCONNECTED -> {
                CURRENT_USER.set(member);
                links.disconnect(link);
            }
            case TRAINER_SUSPENDED -> setAccount(trainer, "TRAINER", "BANNED");
            case SERVICE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SERVICE);
            case SHARE_REVOKED -> shares.revoke(member, share);
            case SHARE_CONSENT_WITHDRAWN -> shares.withdraw(member, link);
            case SENSITIVE_WITHDRAWN -> privacy.withdraw(member, ConsentPurpose.SENSITIVE);
        }
    }

    /** 잠그지 않는 쓰기라면 끝나고도 남을 시간. H2 의 잠금 대기 한도보다는 짧아야 한다. */
    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------ 코칭 API

    private MockHttpServletResponse comment(String text) throws Exception {
        return perform(trainer, post(comments()), "{\"requestId\":\"%s\",\"body\":\"%s\"}".formatted(uuid(), text));
    }

    private MockHttpServletResponse erase(String commentId) throws Exception {
        return perform(trainer, delete(comments() + "/" + commentId), "");
    }

    private MockHttpServletResponse propose(String copyId) throws Exception {
        return perform(trainer, post(schedules()), "{\"requestId\":\"%s\",\"copyId\":\"%s\",\"plannedDates\":[\"%s\"]}"
            .formatted(uuid(), copyId, CoachingTime.today().plusDays(7)));
    }

    private MockHttpServletResponse accept(String scheduleId) throws Exception {
        return perform(member, post(schedules() + "/" + scheduleId + "/decision"),
            "{\"action\":\"ACCEPT\",\"confirmed\":true}");
    }

    private String comments() {
        return "/api/trainer/coaching/links/" + link + "/shares/" + share + "/comments";
    }

    private String schedules() {
        return "/api/trainer/coaching/links/" + link + "/schedules";
    }

    private int notices() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coaching_notices WHERE link_id = ?",
            Integer.class, link);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------ 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        setAccount(userId, role, "ACTIVE");
        return userId;
    }

    private void setAccount(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private String approvedLink() throws Exception {
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        String code = body(perform(trainer, post("/api/trainer/members/code"), ""), 200).path("code").asText();
        String applicationId = body(perform(member, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
        return body(perform(trainer, post("/api/trainer/members/{id}/approve", applicationId), ""), 200)
            .path("linkId").asText();
    }

    private String sharedDiet() {
        String itemId = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', '합성 음식', 300, 'manual')", itemId, member, LocalDate.of(2026, 12, 1));
        String notice = shares.consent(member, link).noticeVersion();
        shares.grant(member, link, new ConsentRequest(notice, true));
        String hash = shares.preview(member, new PreviewRequest(link, ShareItemType.DIET, itemId)).previewHash();
        return shares.create(member, new CreateRequest(link, ShareItemType.DIET, itemId, hash, notice, true)).shareId();
    }

    /** 트레이너 루틴을 초대로 보내고 회원이 수락한 복제본. */
    private String acceptedCopy() throws Exception {
        JsonNode invite = body(perform(trainer, post("/api/trainer/invites"),
            "{\"routineFinalId\":\"%s\"}".formatted(trainerRoutine())), 200);
        return body(perform(member, post("/api/trainer/invites/accept"),
            "{\"code\":\"%s\",\"inviteId\":\"%s\",\"confirmed\":true}".formatted(
                invite.path("code").asText(), invite.path("inviteId").asText())), 200)
            .at("/routine/routineFinalId").asText();
    }

    private String trainerRoutine() {
        Prescription set = new Prescription();
        set.setSetIndex(1);
        set.setSetType("working");
        set.setTargetReps(8);
        set.setTargetRestSec(120);
        RoutineBlock block = new RoutineBlock();
        block.setOrder(1);
        block.setExerciseId("30");
        block.setExerciseName("Bench Press");
        block.setPrimaryMuscles(List.of("chest"));
        block.setEquipmentType("BARBELL");
        block.setDefaultRestSec(120);
        block.setPrescription(List.of(set));
        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setGenerationStatus(GenerationStatus.success);
        payload.setStatusReasonCode(StatusReasonCode.none);
        payload.setSummaryTitle("합성 루틴");
        payload.setTotalEstimatedTime(45);
        payload.setRationaleSummary(List.of());
        payload.setWarnings(List.of());
        payload.setRoutineBlocks(List.of(block));
        RoutineDraftEntity draft = drafts.saveAndFlush(RoutineDraftEntity.builder()
            .userId(trainer).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none).isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of()).build());
        return finals.saveAndFlush(RoutineFinalEntity.builder()
            .routineDraft(draft).userId(trainer).targetSplitLabel("push").finalRoutinePayload(payload)
            .acceptedWithoutEdits(true).userEditSummary(List.of()).savedAt(LocalDateTime.now()).build()).getId();
    }

    // ------------------------------------------------------------ HTTP

    private MockHttpServletResponse perform(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        CURRENT_USER.set(userId);
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
