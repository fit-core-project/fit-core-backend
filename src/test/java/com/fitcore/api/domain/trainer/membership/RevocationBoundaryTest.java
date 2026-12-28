package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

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
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.challenge.ChallengeService;
import com.fitcore.api.domain.trainer.challenge.ChallengeSources;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 회원이 SERVICE 동의 하나를 철회하면 V20 승인, V15 연결·복제본, V16 공유, V19 코칭, V18 챌린지가 함께 닫히고,
 * 다시 동의하고 다시 승인받아도 예전 것이 되살아나지 않는지 공개 API 로 확인한다.
 *
 * <p>역할, 연결, 승인, 공유, 동의는 모두 실제 빈이다. V18 이 바깥에서 받는 ChallengeSources 만 실제 TrainerAccess 와
 * TrainerLinks 로 넘기는 대역이며, 운영 어댑터 자체는 여기서 검증하지 않는다. 모두 합성 자료다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "fit.trainer.sharing-enabled=true",
    // 정리 작업이 대신 닫아 준 것을 철회가 닫은 것으로 착각하지 않게 한다.
    "fit.trainer.sharing-sweep-ms=86400000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RevocationBoundaryTest {
    private static final String CONSENTS = "/api/trainer/privacy/consents/";
    private static final String SHARES = "/api/trainer/shares";
    private static final String COACHING = "/api/trainer/coaching";
    private static final String CHALLENGES = "/api/trainer/challenges/";

    private static final String FOOD = "SECRET-food";
    private static final String COMMENT = "SECRET-comment";
    private static final String ALIAS = "떠날회원";
    private static final List<String> STAYING_ALIASES = List.of("남을회원1", "남을회원2", "남을회원3");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private RoutineDraftRepository drafts;
    @Autowired
    private RoutineFinalRepository finals;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerMemberships memberships;
    @MockitoBean
    private ChallengeSources challengeSources;

    private final ObjectMapper json = new ObjectMapper();
    private final String plannedDate = LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(7).toString();

    /** 철회 전에 실제로 쓰던 연결과 거기에 딸린 것들. */
    private record Before(String trainer, String member, String linkId, String shareId, String commentRequest,
                          String copyId, String scheduleId, String scheduleRequest, String noticeId, JsonNode invite) {
    }

    @Test
    void withdrawingServiceClosesEveryModuleAtOnceAndANewApprovalRevivesNothing() throws Exception {
        connectChallengeToTheRealGates();
        String trainer = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 4, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));

        String staying = null;
        String stayingLink = null;
        for (String alias : STAYING_ALIASES) {
            staying = user("MEMBER");
            consent(staying, ConsentPurpose.SERVICE);
            stayingLink = connect(trainer, staying);
            joinChallenge(staying, stayingLink, alias);
        }
        consent(staying, ConsentPurpose.SENSITIVE);
        String stayingShare = share(staying, stayingLink);

        Before before = useEverything(trainer, user("MEMBER"));
        String member = before.member();
        // 참가한 첫 주에는 목표가 없어 순위가 비어 있다. 예전부터 참가한 것으로 바꿔 철회 전후를 비교한다.
        jdbc.update("UPDATE trainer_challenge_participations SET goal_from = ? WHERE trainer_id = ?",
            LocalDate.of(2026, 1, 5), trainer);
        assertThat(aliasesSeenBy(staying, stayingLink)).hasSize(4).contains(ALIAS);
        assertThat(aliasesSeenBy(member, before.linkId())).hasSize(4).contains(ALIAS);
        assertThat(linkIdsInMemberList(trainer)).contains(before.linkId());
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(4, 4, 0));

        JsonNode withdrawn = body(call(member, delete(CONSENTS + "SERVICE")), 200);

        // 조회가 뒤늦게 정리한 결과가 섞이지 않도록 다른 요청보다 먼저 저장된 상태를 본다.
        assertThat(withdrawn.path("consents").findValuesAsText("granted")).containsOnly("false");
        assertThat(rows("trainer_links WHERE link_id = ? AND revoked_at IS NULL", before.linkId())).isZero();
        assertThat(rows("trainer_memberships WHERE link_id = ? AND open_marker = 1", before.linkId())).isZero();
        assertThat(rows("trainer_share_consents WHERE link_id = ? AND ended_at IS NULL", before.linkId())).isZero();
        // 끝난 공유에는 원본을 가리키는 값도 남지 않는다.
        assertThat(rows("trainer_shares WHERE link_id = ?"
            + " AND (ended_at IS NULL OR item_id IS NOT NULL OR content_hash IS NOT NULL)", before.linkId())).isZero();
        assertThat(rows("trainer_coaching_comments WHERE link_id = ? AND body IS NOT NULL", before.linkId())).isZero();
        assertThat(rows("trainer_coaching_notices WHERE link_id = ?", before.linkId())).isZero();
        assertThat(rows("trainer_coaching_schedules WHERE link_id = ?", before.linkId())).isZero();
        assertClosed(before);
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(4, 3, 1));
        // 받은 루틴은 회원 것이므로 철회해도 계속 쓸 수 있다.
        assertThat(call(member, get("/api/routines/finals/{id}", before.copyId())).getStatus()).isEqualTo(200);
        assertOthersUnaffected(trainer, staying, stayingLink, stayingShare);

        // 동의만 다시 해서는 승인도 공유도 돌아오지 않는다.
        for (ConsentPurpose purpose : List.of(ConsentPurpose.SERVICE, ConsentPurpose.SENSITIVE)) {
            consent(member, purpose);
            assertClosed(before);
            assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        }

        // 같은 트레이너가 새로 승인하면 빈 연결에서 다시 시작한다.
        String newLink = connect(trainer, member);
        assertThat(newLink).isNotEqualTo(before.linkId());
        assertThat(links.active(newLink)).isTrue();
        assertClosed(before);
        assertStartsEmpty(before, newLink);
        assertOthersUnaffected(trainer, staying, stayingLink, stayingShare);

        // 연결이 끝난 뒤에도 본인이 남긴 그룹 별칭과 소개는 직접 지울 수 있다. 응답은 늘 204 라서 행 수로 확인한다.
        assertThat(rows("trainer_challenge_participations WHERE user_id = ?", member)).isEqualTo(1);
        assertThat(call(member, delete(CHALLENGES + before.linkId() + "/participation")).getStatus()).isEqualTo(204);
        assertThat(rows("trainer_challenge_participations WHERE user_id = ?", member)).isZero();
    }

    // ---------------------------------------------------------------- 확인

    @Test
    void regrantWithoutAnEffectiveConsentCannotReopenLegacyApprovalsOrApplications() throws Exception {
        String trainer = trainerWithCapacity();
        String other = trainerWithCapacity();
        String member = user("MEMBER");
        consent(member, ConsentPurpose.SERVICE);
        String link = connect(trainer, member);
        String pending = apply(other, member);
        // 정상 경로에서 생기지 않는 과거 행을 H2에만 구성한다.
        jdbc.update("UPDATE trainer_privacy_consents SET granted = 0 WHERE user_id = ? AND purpose = 'SERVICE'", member);
        assertThat(links.active(link)).isFalse();
        consent(member, ConsentPurpose.SERVICE);
        assertThat(links.active(link)).isFalse();
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        assertThat(rows("trainer_memberships WHERE member_id = ? AND open_marker = 1", member)).isZero();
        assertThat(call(other, post("/api/trainer/members/{id}/approve", pending)).getStatus()).isEqualTo(409);

        String fresh = connect(trainer, member);
        consent(member, ConsentPurpose.SERVICE);
        assertThat(links.active(fresh)).isTrue();
        jdbc.update("DELETE FROM trainer_privacy_consents WHERE user_id = ? AND purpose = 'SERVICE'", member);
        consent(member, ConsentPurpose.SERVICE);
        assertThat(links.active(fresh)).isFalse();
    }

    private String trainerWithCapacity() {
        String trainer = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 4, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        return trainer;
    }

    @Test
    void editingThenRestoringDietWithoutAnInterveningReadEndsOnlyThatSharedItem() throws Exception {
        String trainer = trainerWithCapacity();
        String member = user("MEMBER");
        consent(member, ConsentPurpose.SERVICE);
        consent(member, ConsentPurpose.SENSITIVE);
        String link = connect(trainer, member);
        String item = share(member, link);
        String other = share(member, link);
        body(comment(trainer, link, item, uuid()), 201);
        body(comment(trainer, link, other, uuid()), 201);
        String source = jdbc.queryForObject("SELECT item_id FROM trainer_shares WHERE share_id = ?", String.class, item);
        for (String food : List.of("changed", FOOD)) {
            body(call(member, put("/api/diet-logs/{id}", source),
                "{\"foodName\":\"%s\",\"mealType\":\"lunch\",\"kcal\":300}".formatted(food)), 200);
        }
        assertThat(rows("trainer_shares WHERE share_id = ? AND end_reason = 'SOURCE_CHANGED'", item)).isOne();
        assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", item)).isZero();
        assertThat(rows("trainer_coaching_notices WHERE target_id = ?", item)).isZero();
        assertNotFound(call(trainer, get(comments(link, item))));
        assertNotFound(call(trainer, get(SHARES + "/received/" + link + "/" + item)));
        assertThat(body(call(trainer, get(comments(link, other))), 200).findValuesAsText("body")).containsExactly(COMMENT);
    }

    @Autowired
    private com.fitcore.api.domain.trainer.share.TrainerShareService shares;

    @Test
    void endingJustOneShareErasesItsTextWithoutResettingTheLinkRateLimit() throws Exception {
        String trainer = trainerWithCapacity();
        String member = user("MEMBER");
        consent(member, ConsentPurpose.SERVICE);
        consent(member, ConsentPurpose.SENSITIVE);
        String link = connect(trainer, member);
        String item = share(member, link);
        String other = share(member, link);
        for (int i = 0; i < 10; i++) body(comment(trainer, link, item, uuid()), 201);
        assertThat(call(member, delete(SHARES + "/" + item)).getStatus()).isEqualTo(204);
        assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", item)).isZero();
        assertThat(rows("trainer_coaching_notices WHERE target_id = ?", item)).isZero();
        assertThat(comment(trainer, link, other, uuid()).getStatus()).isEqualTo(429);
        jdbc.update("UPDATE trainer_coaching_comments SET created_at = ? WHERE share_id = ?",
            LocalDateTime.of(2020, 1, 1, 0, 0), item);
        shares.purge();
        assertThat(rows("trainer_coaching_comments WHERE share_id = ?", item)).isZero();
        body(comment(trainer, link, other, uuid()), 201);
    }

    @Test
    void coachingRequestDetectingAnExternalChangeCommitsClosureEvenOn404() throws Exception {
        String trainer = trainerWithCapacity();
        String member = user("MEMBER");
        consent(member, ConsentPurpose.SERVICE);
        consent(member, ConsentPurpose.SENSITIVE);
        String link = connect(trainer, member);
        String item = share(member, link);
        body(comment(trainer, link, item, uuid()), 201);
        String source = jdbc.queryForObject("SELECT item_id FROM trainer_shares WHERE share_id = ?", String.class, item);
        jdbc.update("UPDATE diet_logs SET kcal = 301 WHERE id = ?", source);
        assertNotFound(call(trainer, get(comments(link, item))));
        jdbc.update("UPDATE diet_logs SET kcal = 300 WHERE id = ?", source);
        assertNotFound(call(trainer, get(comments(link, item))));
        assertThat(rows("trainer_shares WHERE share_id = ? AND end_reason = 'SOURCE_CHANGED'", item)).isOne();
        assertThat(rows("trainer_coaching_comments WHERE share_id = ? AND body IS NOT NULL", item)).isZero();
    }

    private void assertClosed(Before before) throws Exception {
        String trainer = before.trainer();
        String member = before.member();
        String linkId = before.linkId();
        assertThat(links.active(linkId)).isFalse();
        assertThat(memberships.approved(linkId)).isFalse();

        for (String party : List.of(trainer, member)) {
            assertNotFound(call(party, get(coaching(linkId) + "/threads")));
            assertNotFound(call(party, get(comments(linkId, before.shareId()))));
            assertNotFound(call(party, get(coaching(linkId) + "/schedules")));
            assertNotFound(comment(party, linkId, before.shareId(), uuid()));
            assertThat(noticeKinds(party)).isEmpty();
        }

        assertThat(linkIdsInMemberList(trainer)).doesNotContain(linkId);
        assertNotFound(call(trainer, get(SHARES + "/received/" + linkId)));
        assertNotFound(call(trainer, get(SHARES + "/received/" + linkId + "/" + before.shareId())));
        // 저장된 결과를 돌려주는 멱등 재요청도 열람 경로다.
        assertNotFound(comment(trainer, linkId, before.shareId(), before.commentRequest()));
        assertNotFound(propose(trainer, linkId, before.copyId(), before.scheduleRequest()));

        assertNotFound(call(member, get(SHARES + "/links/" + linkId)));
        assertNotFound(acceptSchedule(member, linkId, before.scheduleId()));
        assertNotFound(call(member, post(COACHING + "/notices/" + before.noticeId() + "/read")));
        assertNotFound(accept(member, before.invite()));
        assertNotFound(call(member, get(CHALLENGES + linkId)));
    }

    private void assertStartsEmpty(Before before, String newLink) throws Exception {
        String trainer = before.trainer();
        String member = before.member();
        assertThat(body(call(trainer, get(SHARES + "/received/" + newLink)), 200)).isEmpty();
        assertThat(body(call(member, get(SHARES + "/links/" + newLink + "/consent")), 200).path("granted").asBoolean(true))
            .isFalse();
        for (String party : List.of(trainer, member)) {
            assertThat(body(call(party, get(coaching(newLink) + "/threads")), 200)).isEmpty();
            JsonNode schedules = body(call(party, get(coaching(newLink) + "/schedules")), 200);
            assertThat(schedules.path("copies")).isEmpty();
            assertThat(schedules.path("schedules")).isEmpty();
            // 예전 공유 번호를 새 연결에 붙여도 열리지 않는다.
            assertNotFound(call(party, get(comments(newLink, before.shareId()))));
        }
        assertNotFound(call(trainer, get(SHARES + "/received/" + newLink + "/" + before.shareId())));
        assertNotFound(propose(trainer, newLink, before.copyId(), uuid()));

        JsonNode challenge = body(call(member, get(CHALLENGES + newLink)), 200);
        assertThat(challenge.path("status").asText()).isEqualTo("NOT_JOINED");
        assertThat(challenge.path("me").isNull()).isTrue();
        assertThat(challenge.path("entries")).isEmpty();
    }

    private void assertOthersUnaffected(String trainer, String staying, String linkId, String shareId) throws Exception {
        assertThat(aliasesSeenBy(staying, linkId)).containsExactlyInAnyOrderElementsOf(STAYING_ALIASES);
        assertThat(body(call(trainer, get(SHARES + "/received/" + linkId + "/" + shareId)), 200)
            .at("/content/food/name").asText()).isEqualTo(FOOD);
    }

    private void assertNotFound(MockHttpServletResponse response) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(404);
        assertThat(text(response)).doesNotContain("SECRET", ALIAS);
    }

    // ---------------------------------------------------------------- 준비

    /** 회원 한 명이 모든 모듈을 실제로 쓰게 한다. 여기서 열려 있던 것만 나중에 닫혔다고 말할 수 있다. */
    private Before useEverything(String trainer, String member) throws Exception {
        consent(member, ConsentPurpose.SERVICE);
        consent(member, ConsentPurpose.SENSITIVE);
        String linkId = connect(trainer, member);

        JsonNode invite = body(call(trainer, post("/api/trainer/invites"),
            "{\"routineFinalId\":\"%s\"}".formatted(routine(trainer))), 200);
        String copyId = body(accept(member, invite), 200).at("/routine/routineFinalId").asText();

        String shareId = share(member, linkId);
        assertThat(body(call(member, get(SHARES + "/links/" + linkId)), 200)).hasSize(1);
        assertThat(body(call(trainer, get(SHARES + "/received/" + linkId)), 200)).hasSize(1);
        assertThat(body(call(trainer, get(SHARES + "/received/" + linkId + "/" + shareId)), 200)
            .at("/content/food/name").asText()).isEqualTo(FOOD);

        String commentRequest = uuid();
        body(comment(trainer, linkId, shareId, commentRequest), 201);
        String scheduleRequest = uuid();
        String scheduleId = body(propose(trainer, linkId, copyId, scheduleRequest), 201).path("scheduleId").asText();
        assertThat(noticeKinds(member)).containsExactlyInAnyOrder("COMMENT", "SCHEDULE_PROPOSED");
        body(acceptSchedule(member, linkId, scheduleId), 200);
        assertThat(noticeKinds(trainer)).containsExactly("SCHEDULE_ACCEPTED");

        for (String party : List.of(trainer, member)) {
            assertThat(body(call(party, get(coaching(linkId) + "/threads")), 200)).hasSize(1);
            assertThat(body(call(party, get(comments(linkId, shareId))), 200).findValuesAsText("body"))
                .containsExactly(COMMENT);
            JsonNode schedules = body(call(party, get(coaching(linkId) + "/schedules")), 200);
            assertThat(schedules.path("copies")).hasSize(1);
            assertThat(schedules.path("schedules")).hasSize(1);
        }

        // 멱등 재요청과 다시 수락하기도 지금은 열려 있다.
        body(comment(trainer, linkId, shareId, commentRequest), 201);
        body(propose(trainer, linkId, copyId, scheduleRequest), 201);
        body(acceptSchedule(member, linkId, scheduleId), 200);
        String noticeId = body(call(member, get(COACHING + "/notices")), 200).at("/items/0/noticeId").asText();
        assertThat(call(member, post(COACHING + "/notices/" + noticeId + "/read")).getStatus()).isEqualTo(204);

        joinChallenge(member, linkId, ALIAS);
        return new Before(trainer, member, linkId, shareId, commentRequest, copyId, scheduleId, scheduleRequest,
            noticeId, invite);
    }

    private void connectChallengeToTheRealGates() {
        doAnswer(call -> {
            access.requireMember(call.getArgument(0));
            return null;
        }).when(challengeSources).requireMember(anyString());
        when(challengeSources.activeMember(anyString())).thenAnswer(call -> access.activeMember(call.getArgument(0)));
        when(challengeSources.activeTrainer(anyString())).thenAnswer(call -> access.activeTrainer(call.getArgument(0)));
        when(challengeSources.epoch(anyString())).thenAnswer(call -> access.epoch(call.getArgument(0)));
        when(challengeSources.activeLink(anyString())).thenAnswer(call -> links.active(call.getArgument(0)));
        when(challengeSources.memberId(anyString())).thenAnswer(call -> links.memberId(call.getArgument(0)));
        when(challengeSources.trainerId(anyString())).thenAnswer(call -> links.trainerId(call.getArgument(0)));
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    private void consent(String member, ConsentPurpose purpose) throws Exception {
        body(call(member, put(CONSENTS + purpose),
            "{\"version\":\"%s\",\"confirmed\":true}".formatted(purpose.version())), 200);
    }

    /** 참여 코드, 회원 신청, 트레이너 승인. */
    private String connect(String trainer, String member) throws Exception {
        return body(call(trainer, post("/api/trainer/members/{id}/approve", apply(trainer, member))), 200)
            .path("linkId").asText();
    }

    private String apply(String trainer, String member) throws Exception {
        String code = body(call(trainer, post("/api/trainer/members/code")), 200).path("code").asText();
        return body(call(member, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
    }

    /** 이 트레이너에게 제공하는 동의, 미리보기, 항목 승인. */
    private String share(String member, String linkId) throws Exception {
        String itemId = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', ?, 300, 'manual')", itemId, member, LocalDate.of(2026, 12, 1), FOOD);
        String consent = SHARES + "/links/" + linkId + "/consent";
        String notice = body(call(member, get(consent)), 200).path("noticeVersion").asText();
        body(call(member, put(consent), "{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice)), 200);
        String hash = body(call(member, post(SHARES + "/preview"),
            "{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\"}".formatted(linkId, itemId)), 200)
            .path("previewHash").asText();
        return body(call(member, post(SHARES), ("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\","
            + "\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}")
            .formatted(linkId, itemId, hash, notice)), 200).path("shareId").asText();
    }

    private void joinChallenge(String member, String linkId, String alias) throws Exception {
        MockHttpServletResponse joined = call(member, post(CHALLENGES + linkId + "/participation"),
            ("{\"alias\":\"%s\",\"color\":\"BLUE\",\"avatar\":\"LEAF\",\"weeklyGoal\":3,\"visibility\":\"GROUP\","
                + "\"noticeVersion\":\"%s\",\"confirmed\":true}").formatted(alias, ChallengeService.JOIN_NOTICE_VERSION));
        assertThat(joined.getStatus()).as(text(joined)).isEqualTo(204);
    }

    private List<String> aliasesSeenBy(String member, String linkId) throws Exception {
        JsonNode board = body(call(member, get(CHALLENGES + linkId)), 200);
        assertThat(board.path("status").asText()).isEqualTo("OPEN");
        return board.path("entries").findValuesAsText("alias");
    }

    private String routine(String owner) {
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
            .userId(owner).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none).isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of()).build());
        return finals.saveAndFlush(RoutineFinalEntity.builder()
            .routineDraft(draft).userId(owner).targetSplitLabel("push").finalRoutinePayload(payload)
            .acceptedWithoutEdits(true).userEditSummary(List.of()).savedAt(LocalDateTime.now()).build()).getId();
    }

    // ---------------------------------------------------------------- 요청

    private static String coaching(String linkId) {
        return COACHING + "/links/" + linkId;
    }

    private static String comments(String linkId, String shareId) {
        return coaching(linkId) + "/shares/" + shareId + "/comments";
    }

    private MockHttpServletResponse comment(String author, String linkId, String shareId, String requestId)
        throws Exception {
        return call(author, post(comments(linkId, shareId)),
            "{\"requestId\":\"%s\",\"body\":\"%s\"}".formatted(requestId, COMMENT));
    }

    private MockHttpServletResponse propose(String trainer, String linkId, String copyId, String requestId)
        throws Exception {
        return call(trainer, post(coaching(linkId) + "/schedules"),
            "{\"requestId\":\"%s\",\"copyId\":\"%s\",\"plannedDates\":[\"%s\"]}".formatted(requestId, copyId, plannedDate));
    }

    private MockHttpServletResponse acceptSchedule(String member, String linkId, String scheduleId) throws Exception {
        return call(member, post(coaching(linkId) + "/schedules/" + scheduleId + "/decision"),
            "{\"action\":\"ACCEPT\",\"confirmed\":true}");
    }

    private List<String> noticeKinds(String userId) throws Exception {
        return body(call(userId, get(COACHING + "/notices")), 200).path("items").findValuesAsText("kind");
    }

    private List<String> linkIdsInMemberList(String trainer) throws Exception {
        return body(call(trainer, get("/api/trainer/members")), 200).findValuesAsText("linkId");
    }

    private MockHttpServletResponse accept(String member, JsonNode invite) throws Exception {
        return call(member, post("/api/trainer/invites/accept"), "{\"code\":\"%s\",\"inviteId\":\"%s\",\"confirmed\":true}"
            .formatted(invite.path("code").asText(), invite.path("inviteId").asText()));
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        return call(userId, request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 매번 새로 만든 토큰을 쓴다. 옛 토큰이 막힌 것을 연결이 막힌 것으로 착각하지 않기 위해서다. */
    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private int rows(String fromWhere, String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + fromWhere, Integer.class, id);
        return count == null ? 0 : count;
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
