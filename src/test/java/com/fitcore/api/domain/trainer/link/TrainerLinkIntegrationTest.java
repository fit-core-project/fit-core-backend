package com.fitcore.api.domain.trainer.link;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.dto.FinalRoutinePayload;
import com.fitcore.api.domain.routine.dto.Prescription;
import com.fitcore.api.domain.routine.dto.RoutineBlock;
import com.fitcore.api.domain.routine.dto.SubstitutionCandidates;
import com.fitcore.api.domain.routine.entity.RoutineDraftEntity;
import com.fitcore.api.domain.routine.entity.RoutineFinalEntity;
import com.fitcore.api.domain.routine.repository.RoutineDraftRepository;
import com.fitcore.api.domain.routine.repository.RoutineFinalRepository;
import com.fitcore.api.domain.routine.request.RoutineGenerateRequest;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * Two trainers and two members against the real services and schema. Only the V14 role API and the membership
 * approvals are simulated. The simulated approval knows nothing about roles, epochs or cut links, so these tests also
 * show that this module checks those itself.
 */
@SpringBootTest(properties = "fit.trainer.enabled=true")
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class TrainerLinkIntegrationTest {
    private static final String TRAINER = "TRAINER";
    private static final String MEMBER = "MEMBER";
    private static final ThreadLocal<String> CURRENT_USER = new ThreadLocal<>();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerLinkRepository linkRepository;
    @Autowired
    private UserRepository users;
    @Autowired
    private RoutineDraftRepository drafts;
    @Autowired
    private RoutineFinalRepository finals;
    @Autowired
    private WithdrawnUserDataPurger purger;
    @MockitoBean
    private SecurityUtils securityUtils;
    @MockitoBean
    private TrainerAccess access;
    @MockitoBean
    private TrainerMemberships memberships;

    private final Map<String, String> roles = new ConcurrentHashMap<>();
    private final Map<String, Long> epochs = new ConcurrentHashMap<>();
    private final Set<String> approvedLinks = ConcurrentHashMap.newKeySet();

    private String trainerA;
    private String trainerB;
    private String memberA;
    private String memberB;
    private String routineA;

    @BeforeEach
    void setUp() {
        when(securityUtils.getCurrentUserId()).thenAnswer(call -> CURRENT_USER.get());
        when(access.activeTrainer(anyString())).thenAnswer(call -> hasRole(call.getArgument(0), TRAINER));
        when(access.activeMember(anyString())).thenAnswer(call -> hasRole(call.getArgument(0), MEMBER));
        when(access.epoch(anyString())).thenAnswer(call -> epochs.getOrDefault(call.<String>getArgument(0), 1L));
        doAnswer(call -> requireRole(call.getArgument(0), TRAINER)).when(access).requireTrainer(anyString());
        doAnswer(call -> requireRole(call.getArgument(0), MEMBER)).when(access).requireMember(anyString());
        when(memberships.approved(anyString())).thenAnswer(call -> approvedLinks.contains(call.<String>getArgument(0)));
        when(memberships.requireApprovedLink(anyString(), anyString())).thenAnswer(call -> linkRepository
            .findOpenId(call.getArgument(0), call.getArgument(1))
            .filter(approvedLinks::contains)
            .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_DENIED)));

        trainerA = user(TRAINER, "코치A");
        trainerB = user(TRAINER, null);
        memberA = user(MEMBER, "회원A");
        memberB = user(MEMBER, null);
        routineA = routine(trainerA);
    }

    @AfterEach
    void clearUser() {
        CURRENT_USER.remove();
    }

    @Test
    void previewAndCopyCarryOnlyWhitelistedFieldsAndTheCopyIsPlayable() throws Exception {
        String linkId = approve(trainerA, memberA);
        String original = storedPayload(routineA);
        JsonNode invite = invite(trainerA, routineA);
        String code = invite.path("code").asText();
        assertThat(code).hasSize(16);
        assertThat(Instant.parse(invite.path("expiresAt").asText()))
            .isBetween(Instant.now().plusSeconds(86_300), Instant.now().plusSeconds(86_401));
        assertThat(jdbc.queryForList("SELECT * FROM trainer_invites WHERE invite_id = ?", invite.path("inviteId").asText())
            .toString()).doesNotContain(code);

        MockHttpServletResponse previewed = preview(memberA, code);
        assertThat(previewed.getStatus()).isEqualTo(200);
        assertThat(previewed.getHeader("Cache-Control")).isEqualTo("no-store");
        assertNothingPrivate(text(previewed));
        JsonNode preview = json(previewed);
        assertThat(preview.path("trainerAlias").asText()).isEqualTo("코치A");
        assertThat(preview.path("totalEstimatedTime").asInt()).isEqualTo(45);
        assertThat(preview.path("routineBlocks").get(0).path("prescription").findValuesAsText("setIndex"))
            .containsExactly("1", "2");

        MockHttpServletResponse accepted = accept(memberA, code, invite.path("inviteId").asText());
        assertThat(accepted.getStatus()).isEqualTo(200);
        assertThat(accepted.getHeader("Cache-Control")).isEqualTo("no-store");
        assertNothingPrivate(text(accepted));
        assertThat(json(accepted).path("linkId").asText()).isEqualTo(linkId);
        JsonNode copy = json(accepted).path("routine");
        assertThat(copy.path("userId").asText()).isEqualTo(memberA);
        assertThat(copy.path("routineFinalId").asText()).isNotBlank().isNotEqualTo(routineA);
        assertThat(copy.path("finalRoutinePayload").path("routineBlocks")).isEqualTo(preview.path("routineBlocks"));
        assertThat(copy.path("finalRoutinePayload").path("summaryTitle").asText()).isEqualTo("가져온 루틴");
        assertThat(copy.path("finalRoutinePayload").path("generationStatus").asText()).isEqualTo("success");
        assertThat(jdbc.queryForObject("SELECT user_id FROM routine_drafts WHERE routine_draft_id = ?",
            String.class, copy.path("routineDraftId").asText())).isEqualTo(memberA);
        assertThat(storedPayload(routineA)).isEqualTo(original);

        String copyId = copy.path("routineFinalId").asText();
        assertThat(perform(memberA, get("/api/routines/finals/{id}", copyId)).getStatus()).isEqualTo(200);
        assertThat(perform(trainerA, get("/api/routines/finals/{id}", copyId)).getStatus()).isEqualTo(403);
        assertThat(perform(memberA, post("/api/workouts"), """
            {"workoutDate":"2026-05-18","sourceRoutineFinalId":"%s","sets":[{"exerciseOrder":1,"exerciseId":"30",
             "exerciseNameSnapshot":"Bench Press","setIndex":1,"reps":8,"rir":2,"restSec":120}]}
            """.formatted(copyId)).getStatus()).isEqualTo(201);
    }

    @Test
    void retryReturnsTheSameCopyButACutLinkIsNeverReopenedByTheOldCode() throws Exception {
        String linkId = approve(trainerA, memberA);
        JsonNode invite = invite(trainerA, routineA);
        JsonNode first = accepted(memberA, invite);
        assertThat(first.path("linkId").asText()).isEqualTo(linkId);
        expire(invite);

        assertThat(accepted(memberA, invite)).isEqualTo(first);
        assertThat(preview(memberA, invite.path("code").asText()).getStatus()).isEqualTo(200);
        assertThat(copiesOf(memberA)).isEqualTo(1);
        assertRejected(memberB, invite);

        assertThat(perform(memberA, delete("/api/trainer/links/{id}", linkId)).getStatus()).isEqualTo(204);
        assertThat(perform(memberA, delete("/api/trainer/links/{id}", linkId)).getStatus()).isEqualTo(204);
        assertThat(links.active(linkId)).isFalse();
        assertRejected(memberA, invite);
        assertThat(copiesOf(memberA)).isEqualTo(1);

        JsonNode next = invite(trainerA, routineA);
        assertThat(accept(memberA, next.path("code").asText(), next.path("inviteId").asText()).getStatus())
            .isEqualTo(403);
        assertThat(linksOf(memberA)).isEqualTo(1);

        String approvedAgain = approve(trainerA, memberA);
        assertThat(accept(memberA, invite.path("code").asText(), invite.path("inviteId").asText()).getStatus())
            .isEqualTo(404);
        assertThat(accepted(memberA, next).path("linkId").asText()).isEqualTo(approvedAgain).isNotEqualTo(linkId);
        assertThat(links.active(linkId)).isFalse();
        assertThat(links.activeLinkIds(memberA)).containsExactly(approvedAgain);
    }

    @Test
    void everyUnusableInviteLooksTheSameWithOrWithoutApproval() throws Exception {
        String linkId = approve(trainerA, memberA);
        MockHttpServletResponse unknown = preview(memberA, "0000000000000000");
        assertThat(unknown.getStatus()).isEqualTo(404);
        assertThat(unknown.getHeader("Cache-Control")).isEqualTo("no-store");
        String unknownCode = json(unknown).path("code").asText();

        JsonNode expired = invite(trainerA, routineA);
        expire(expired);
        JsonNode revoked = invite(trainerA, routineA);
        assertThat(perform(trainerA, delete("/api/trainer/invites/{id}", revoked.path("inviteId").asText())).getStatus())
            .isEqualTo(204);
        for (JsonNode invite : List.of(expired, revoked)) {
            for (String member : List.of(memberA, memberB)) {
                assertRejected(member, invite);
                assertThat(json(preview(member, invite.path("code").asText())).path("code").asText())
                    .isEqualTo(unknownCode);
            }
        }

        JsonNode mismatched = invite(trainerA, routineA);
        assertThat(accept(memberA, mismatched.path("code").asText(), revoked.path("inviteId").asText()).getStatus())
            .isEqualTo(404);
        assertThat(copiesOf(memberA)).isZero();
        assertThat(links.activeLinkIds(memberA)).containsExactly(linkId);
        assertThat(linksOf(memberB)).isZero();
        verify(memberships, never()).requireApprovedLink(anyString(), anyString());
    }

    @Test
    void aLiveCodeWithoutThisTrainersApprovalRevealsAndCreatesNothing() throws Exception {
        approve(trainerB, memberA);
        approve(trainerA, memberB);
        JsonNode invite = invite(trainerA, routineA);

        assertNotApproved(memberA, invite);
        assertThat(copiesOf(memberA)).isZero();
        assertThat(count("trainer_links", "trainer_id", trainerA)).isEqualTo(1);
        assertThat(statusOf(trainerA, invite)).isEqualTo("ACTIVE");

        String linkId = approve(trainerA, memberA);
        assertThat(accepted(memberA, invite).path("linkId").asText()).isEqualTo(linkId);
        assertThat(count("trainer_links", "trainer_id", trainerA)).isEqualTo(2);
    }

    @Test
    void aLinkFromBeforeApprovalsIsInertButCanStillBeCut() throws Exception {
        String legacy = openLink(trainerA, memberA);

        assertInactive(legacy);
        assertThat(json(perform(memberA, get("/api/trainer/links")))).isEmpty();
        assertThat(json(perform(trainerA, get("/api/trainer/links")))).isEmpty();
        assertNotApproved(memberA, invite(trainerA, routineA));
        assertThat(copiesOf(memberA)).isZero();
        assertThat(linksOf(memberA)).isEqualTo(1);

        assertThat(perform(memberA, delete("/api/trainer/links/{id}", legacy)).getStatus()).isEqualTo(204);
        assertThat(linkRepository.findById(legacy).orElseThrow().getRevokedAt()).isNotNull();
    }

    @Test
    void losingTheApprovalBlocksUsedAndNewCodesAtOnce() throws Exception {
        String linkId = approve(trainerA, memberA);
        JsonNode used = invite(trainerA, routineA);
        accepted(memberA, used);
        JsonNode open = invite(trainerA, routineA);

        approvedLinks.remove(linkId);
        assertInactive(linkId);
        assertRejected(memberA, used);
        assertNotApproved(memberA, open);
        assertThat(copiesOf(memberA)).isEqualTo(1);
        assertThat(linksOf(memberA)).isEqualTo(1);
    }

    @Test
    void anApprovedLinkOfAnotherPairIsNotAccepted() throws Exception {
        String otherTrainer = approve(trainerB, memberA);
        String otherMember = approve(trainerA, memberB);
        JsonNode invite = invite(trainerA, routineA);

        for (String answer : Arrays.asList(otherTrainer, otherMember, "missing", null)) {
            doReturn(answer).when(memberships).requireApprovedLink(trainerA, memberA);
            assertNotApproved(memberA, invite);
        }
        assertThat(copiesOf(memberA)).isZero();
        assertThat(statusOf(trainerA, invite)).isEqualTo("ACTIVE");
    }

    /**
     * The approval lookup loads the open link, then the trainer cuts it before the accept has its lock. The state
     * loaded first must not win, neither for a new accept nor for a retry.
     */
    @Test
    void aLinkCutBetweenTheApprovalCheckAndTheLockIsNoticed() throws Exception {
        for (String member : List.of(memberA, memberB)) {
            boolean retry = member.equals(memberB);
            String linkId = approve(trainerA, member);
            JsonNode invite = invite(trainerA, routineA);
            if (retry) accepted(member, invite);
            doAnswer(call -> {
                assertThat(linkRepository.findById(linkId).orElseThrow().getRevokedAt()).isNull();
                assertThat(inAnotherThread(() -> perform(trainerA, delete("/api/trainer/links/{id}", linkId)))
                    .getStatus()).isEqualTo(204);
                return linkId;
            }).when(memberships).requireApprovedLink(trainerA, member);

            assertThat(accept(member, invite.path("code").asText(), invite.path("inviteId").asText()).getStatus())
                .isEqualTo(403);
            assertThat(links.active(linkId)).isFalse();
            assertThat(linksOf(member)).isEqualTo(1);
            assertThat(copiesOf(member)).isEqualTo(retry ? 1 : 0);
            assertThat(statusOf(trainerA, invite)).isEqualTo(retry ? "USED" : "ACTIVE");
        }
    }

    @Test
    void suspendingTheTrainerKillsTheInviteForGoodEvenAfterRestore() throws Exception {
        approve(trainerA, memberA);
        JsonNode invite = invite(trainerA, routineA);
        roles.remove(trainerA);
        epochs.put(trainerA, 2L);
        assertRejected(memberA, invite);

        roles.put(trainerA, TRAINER);
        epochs.put(trainerA, 3L);
        assertRejected(memberA, invite);
        assertThat(statusOf(trainerA, invite)).isEqualTo("REVOKED");
    }

    @Test
    void linkRequiresBothRolesAndEpochsAndIsReplacedNotRevived() throws Exception {
        String linkId = approve(trainerA, memberA);
        accepted(memberA, invite(trainerA, routineA));
        assertThat(links.memberId(linkId)).isEqualTo(memberA);
        assertThat(links.trainerId(linkId)).isEqualTo(trainerA);

        for (String side : List.of(trainerA, memberA)) {
            String role = roles.remove(side);
            assertInactive(linkId);
            roles.put(side, role);
            assertThat(links.active(linkId)).isTrue();
        }

        epochs.put(memberA, 2L);
        assertInactive(linkId);
        JsonNode next = invite(trainerA, routineA);
        assertNotApproved(memberA, next);
        assertThat(linksOf(memberA)).isEqualTo(1);

        String replacement = approve(trainerA, memberA);
        assertThat(accepted(memberA, next).path("linkId").asText()).isEqualTo(replacement).isNotEqualTo(linkId);
        assertInactive(linkId);
        assertThat(links.activeLinkIds(trainerA)).containsExactly(replacement);

        epochs.put(trainerA, 2L);
        assertInactive(replacement);
        assertThat(links.active(null)).isFalse();
        assertThat(links.active("missing")).isFalse();
    }

    @Test
    void usersOutsideALinkSeeAndChangeNothing() throws Exception {
        String linkA = approve(trainerA, memberA);
        String linkB = approve(trainerB, memberB);
        accepted(memberA, invite(trainerA, routineA));
        accepted(memberB, invite(trainerB, routine(trainerB)));
        JsonNode open = invite(trainerA, routineA);

        assertThat(links.activeLinkIds(trainerA)).containsExactly(linkA);
        assertThat(links.activeLinkIds(memberB)).containsExactly(linkB);
        JsonNode memberView = json(perform(memberA, get("/api/trainer/links")));
        assertThat(memberView).hasSize(1);
        assertThat(memberView.get(0).path("linkId").asText()).isEqualTo(linkA);
        assertThat(memberView.get(0).path("partnerAlias").asText()).isEqualTo("코치A");
        assertThat(json(perform(trainerA, get("/api/trainer/links"))).get(0).path("partnerAlias").asText()).isEqualTo("회원A");
        assertThat(json(perform(memberB, get("/api/trainer/links"))).get(0).path("partnerAlias").asText()).isEqualTo("트레이너");
        assertThat(json(perform(trainerB, get("/api/trainer/links"))).get(0).path("partnerAlias").asText()).isEqualTo("회원");

        for (String stranger : List.of(trainerB, memberB)) {
            assertThat(perform(stranger, delete("/api/trainer/links/{id}", linkA)).getStatus()).isEqualTo(404);
        }
        assertThat(perform(trainerB, delete("/api/trainer/invites/{id}", open.path("inviteId").asText())).getStatus())
            .isEqualTo(404);
        assertThat(links.active(linkA)).isTrue();
        assertThat(statusOf(trainerA, open)).isEqualTo("ACTIVE");
        assertThat(json(perform(trainerB, get("/api/trainer/invites")))).hasSize(1);
    }

    @Test
    void rolesDemoAndOwnershipAreEnforced() throws Exception {
        assertThat(create(trainerB, routineA).getStatus()).isEqualTo(404);
        assertThat(create(trainerA, UUID.randomUUID().toString()).getStatus()).isEqualTo(404);
        assertThat(create(memberA, routineA).getStatus()).isEqualTo(403);
        assertThat(perform(memberA, get("/api/trainer/invites")).getStatus()).isEqualTo(403);

        JsonNode invite = invite(trainerA, routineA);
        for (String trainer : List.of(trainerA, trainerB)) {
            assertThat(preview(trainer, invite.path("code").asText()).getStatus()).isEqualTo(403);
            assertThat(accept(trainer, invite.path("code").asText(), invite.path("inviteId").asText()).getStatus())
                .isEqualTo(403);
        }

        // Even a role lookup that wrongly accepted the shared demo account must not let it in.
        String demo = "demo-user-001";
        roles.put(demo, MEMBER);
        assertThat(preview(demo, invite.path("code").asText()).getStatus()).isEqualTo(403);
        assertThat(perform(demo, get("/api/trainer/links")).getStatus()).isEqualTo(403);
        roles.put(demo, TRAINER);
        assertThat(create(demo, routineA).getStatus()).isEqualTo(403);
        assertThat(perform(user("ADMIN", null), get("/api/trainer/links")).getStatus()).isEqualTo(403);
    }

    @Test
    void malformedRequestsAreBadRequests() throws Exception {
        JsonNode invite = invite(trainerA, routineA);
        String code = invite.path("code").asText();
        String id = invite.path("inviteId").asText();
        for (String body : List.of("{", "{}",
            "{\"code\":\"%s\",\"inviteId\":\"%s\"}".formatted(code, id),
            "{\"code\":\"%s\",\"inviteId\":\"%s\",\"confirmed\":false}".formatted(code, id),
            "{\"code\":\"%s\",\"confirmed\":true}".formatted(code),
            "{\"code\":\" \",\"inviteId\":\"%s\",\"confirmed\":true}".formatted(id))) {
            MockHttpServletResponse response = perform(memberA, post("/api/trainer/invites/accept"), body);
            assertThat(response.getStatus()).as(body).isEqualTo(400);
            assertThat(text(response)).doesNotContain(code);
        }
        assertThat(perform(memberA, post("/api/trainer/invites/preview"), "{}").getStatus()).isEqualTo(400);
        assertThat(perform(trainerA, post("/api/trainer/invites"), "{}").getStatus()).isEqualTo(400);

        String unplayable = routine(trainerA);
        jdbc.update("UPDATE routine_finals SET final_routine_payload = '{}' WHERE routine_final_id = ?", unplayable);
        assertThat(create(trainerA, unplayable).getStatus()).isEqualTo(400);
        assertThat(statusOf(trainerA, invite)).isEqualTo("ACTIVE");
    }

    @Test
    void inviteListShowsStatusesAndNeverTheCode() throws Exception {
        approve(trainerA, memberA);
        JsonNode used = invite(trainerA, routineA);
        accepted(memberA, used);
        JsonNode expired = invite(trainerA, routineA);
        expire(expired);
        JsonNode revoked = invite(trainerA, routineA);
        for (JsonNode invite : List.of(revoked, used)) {
            assertThat(perform(trainerA, delete("/api/trainer/invites/{id}", invite.path("inviteId").asText())).getStatus())
                .isEqualTo(204);
        }

        assertThat(statusOf(trainerA, used)).isEqualTo("USED");
        assertThat(statusOf(trainerA, expired)).isEqualTo("EXPIRED");
        assertThat(statusOf(trainerA, revoked)).isEqualTo("REVOKED");
        String list = text(perform(trainerA, get("/api/trainer/invites")));
        for (JsonNode invite : List.of(used, expired, revoked)) {
            assertThat(list).contains(invite.path("inviteId").asText()).doesNotContain(invite.path("code").asText());
        }
    }

    @Test
    void guessingIsLimitedPerMember() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertThat(preview(memberA, "000000000000000" + i).getStatus()).isEqualTo(404);
        }
        MockHttpServletResponse limited = preview(memberA, invite(trainerA, routineA).path("code").asText());
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(Integer.parseInt(limited.getHeader("Retry-After"))).isBetween(1, 60);
        assertThat(limited.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(json(limited).path("code").asText()).isEqualTo("TRAINER_RATE_LIMIT");
        assertThat(preview(memberB, "0000000000000000").getStatus()).isEqualTo(404);
    }

    @Test
    void onlyOneOfTwoMembersRacingForACodeGetsIt() throws Exception {
        String linkA = approve(trainerA, memberA);
        String linkB = approve(trainerA, memberB);
        JsonNode invite = invite(trainerA, routineA);
        List<MockHttpServletResponse> responses = race(List.of(memberA, memberB), List.of(invite, invite));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(200, 404);
        assertThat(copiesOf(memberA) + copiesOf(memberB)).isEqualTo(1);
        assertThat(links.activeLinkIds(trainerA)).containsExactlyInAnyOrder(linkA, linkB);
    }

    @Test
    void aDoubleClickMakesOneCopy() throws Exception {
        approve(trainerA, memberA);
        JsonNode invite = invite(trainerA, routineA);
        List<MockHttpServletResponse> responses =
            race(List.of(memberA, memberA, memberA), List.of(invite, invite, invite));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(200);
        JsonNode expected = json(responses.get(0));
        assertThat(expected.path("routine").path("savedAt").asText()).isNotBlank();
        assertThat(json(responses.get(1))).isEqualTo(expected);
        assertThat(json(responses.get(2))).isEqualTo(expected);
        assertThat(copiesOf(memberA)).isEqualTo(1);
    }

    @Test
    void twoInvitesFromOneTrainerAcceptedTogetherShareOneLink() throws Exception {
        String linkId = approve(trainerA, memberA);
        List<MockHttpServletResponse> responses = race(List.of(memberA, memberA),
            List.of(invite(trainerA, routineA), invite(trainerA, routineA)));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(200);
        for (MockHttpServletResponse response : responses) {
            assertThat(json(response).path("linkId").asText()).isEqualTo(linkId);
        }
        assertThat(copiesOf(memberA)).isEqualTo(2);
        assertThat(links.activeLinkIds(memberA)).containsExactly(linkId);
        assertThat(linksOf(memberA)).isEqualTo(1);
    }

    /** H2 cannot reproduce InnoDB's index-lock deadlock; run this one against MariaDB as well. */
    @Test
    void cuttingALinkWhileAnotherInviteIsAcceptedAlwaysCutsIt() throws Exception {
        String linkId = approve(trainerA, memberA);
        accepted(memberA, invite(trainerA, routineA));
        JsonNode second = invite(trainerA, routineA);
        List<MockHttpServletResponse> responses = race(List.of(
            () -> perform(trainerA, delete("/api/trainer/links/{id}", linkId)),
            () -> accept(memberA, second.path("code").asText(), second.path("inviteId").asText())));

        // Either may come first. An accept that comes second is refused instead of reconnecting the two.
        assertThat(responses.get(0).getStatus()).isEqualTo(204);
        assertThat(responses.get(1).getStatus()).isIn(200, 403);
        boolean acceptedFirst = responses.get(1).getStatus() == 200;
        assertThat(links.active(linkId)).isFalse();
        assertThat(linksOf(memberA)).isEqualTo(1);
        assertThat(copiesOf(memberA)).isEqualTo(acceptedFirst ? 2 : 1);
        assertThat(statusOf(trainerA, second)).isEqualTo(acceptedFirst ? "USED" : "ACTIVE");
    }

    @Test
    void withdrawalPurgeRunsUnchangedAndLeavesTheOtherSideIntact() throws Exception {
        approve(trainerA, memberA);
        approve(trainerA, memberB);
        JsonNode invite = invite(trainerA, routineA);
        String copyId = accepted(memberA, invite).path("routine").path("routineFinalId").asText();
        accepted(memberB, invite(trainerA, routineA));

        purge(memberB);
        assertThat(count("trainer_links", "member_id", memberB)).isZero();
        assertThat(count("trainer_invites", "member_id", memberB)).isZero();
        assertThat(count("trainer_invites", "trainer_id", trainerA)).isEqualTo(2);

        purge(trainerA);
        assertThat(count("trainer_invites", "trainer_id", trainerA)).isZero();
        assertThat(count("trainer_links", "trainer_id", trainerA)).isZero();
        assertThat(perform(memberA, get("/api/routines/finals/{id}", copyId)).getStatus()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- helpers

    private boolean hasRole(String userId, String role) {
        return role.equals(roles.get(userId));
    }

    private Object requireRole(String userId, String role) {
        if (!hasRole(userId, role)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        return null;
    }

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").name("SECRET name").nickname(nickname).build()).getUserId();
        roles.put(userId, role);
        return userId;
    }

    /** What the membership module does: closes the pair's leftover open link, opens a new one and records approval. */
    private String approve(String trainerId, String memberId) {
        jdbc.update("UPDATE trainer_links SET revoked_at = ?, active_marker = NULL"
            + " WHERE trainer_id = ? AND member_id = ? AND revoked_at IS NULL", utcNow(), trainerId, memberId);
        String linkId = openLink(trainerId, memberId);
        approvedLinks.add(linkId);
        return linkId;
    }

    /** An open link nobody approved, like every link from before approvals existed. */
    private String openLink(String trainerId, String memberId) {
        return linkRepository.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(trainerId)
            .memberId(memberId)
            .trainerEpoch(epochs.getOrDefault(trainerId, 1L))
            .memberEpoch(epochs.getOrDefault(memberId, 1L))
            .createdAt(utcNow())
            .build()).getId();
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    /** Every field that must not travel contains SECRET, and set indexes start at 0 as in old records. */
    private String routine(String ownerId) {
        SubstitutionCandidates substitute = new SubstitutionCandidates();
        substitute.setExerciseId("31");
        substitute.setExerciseName("SECRET substitute");
        substitute.setReason("SECRET shoulder pain");

        List<Prescription> sets = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Prescription set = new Prescription();
            set.setSetIndex(i);
            set.setSetType("working");
            set.setTargetReps(8);
            set.setTargetWeightKg(new BigDecimal("97.5"));
            set.setTargetRestSec(120);
            sets.add(set);
        }

        RoutineBlock block = new RoutineBlock();
        block.setOrder(1);
        block.setExerciseId("30");
        block.setExerciseName("Bench Press");
        block.setPrimaryMuscles(List.of("chest"));
        block.setEquipmentType("BARBELL");
        block.setDefaultRestSec(120);
        block.setPrescription(sets);
        block.setExerciseRationale("SECRET knee history");
        block.setSubstitutionCandidates(List.of(substitute));

        FinalRoutinePayload payload = new FinalRoutinePayload();
        payload.setFallback(true);
        payload.setGenerationStatus(GenerationStatus.fallback);
        payload.setStatusReasonCode(StatusReasonCode.ai_schema_mismatch);
        payload.setSummaryTitle("SECRET title");
        payload.setTotalEstimatedTime(45);
        payload.setRationaleSummary(List.of("SECRET rationale"));
        payload.setWarnings(List.of("SECRET warning"));
        payload.setRoutineBlocks(List.of(block));

        RoutineDraftEntity draft = drafts.save(RoutineDraftEntity.builder()
            .userId(ownerId)
            .sourceProfileVersion(1)
            .targetSplitLabel("SECRET split")
            .generationStatus(GenerationStatus.success)
            .statusReasonCode(StatusReasonCode.none)
            .isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest())
            .responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of())
            .build());
        return finals.save(RoutineFinalEntity.builder()
            .routineDraft(draft)
            .userId(ownerId)
            .targetWorkoutDate(LocalDate.of(2026, 5, 18))
            .targetSplitLabel("SECRET split")
            .finalRoutinePayload(payload)
            .acceptedWithoutEdits(false)
            .userEditSummary(List.of("SECRET edit"))
            .savedAt(LocalDateTime.now())
            .build()).getId();
    }

    private void assertNothingPrivate(String body) {
        assertThat(body).doesNotContain("SECRET", "97.5", trainerA, routineA, "ai_schema_mismatch");
    }

    private void assertInactive(String linkId) {
        assertThat(links.active(linkId)).isFalse();
        assertThat(links.activeLinkIds(trainerA)).doesNotContain(linkId);
        assertThat(links.activeLinkIds(memberA)).doesNotContain(linkId);
        assertThatThrownBy(() -> links.memberId(linkId)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> links.trainerId(linkId)).isInstanceOf(BusinessException.class);
    }

    private void assertRejected(String memberId, JsonNode invite) throws Exception {
        assertThat(preview(memberId, invite.path("code").asText()).getStatus()).isEqualTo(404);
        assertThat(accept(memberId, invite.path("code").asText(), invite.path("inviteId").asText()).getStatus())
            .isEqualTo(404);
    }

    /** The code is alive, but the trainer has not approved this member: 403 and nothing about the routine. */
    private void assertNotApproved(String memberId, JsonNode invite) throws Exception {
        String code = invite.path("code").asText();
        for (MockHttpServletResponse response : List.of(
            preview(memberId, code), accept(memberId, code, invite.path("inviteId").asText()))) {
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(text(response)).doesNotContain(code, "Bench Press", "routineBlocks", "코치A");
        }
    }

    private MockHttpServletResponse create(String userId, String routineFinalId) throws Exception {
        return perform(userId, post("/api/trainer/invites"), "{\"routineFinalId\":\"%s\"}".formatted(routineFinalId));
    }

    private JsonNode invite(String trainerId, String routineFinalId) throws Exception {
        MockHttpServletResponse response = create(trainerId, routineFinalId);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        return json(response);
    }

    private MockHttpServletResponse preview(String userId, String code) throws Exception {
        return perform(userId, post("/api/trainer/invites/preview"), "{\"code\":\"%s\"}".formatted(code));
    }

    private MockHttpServletResponse accept(String userId, String code, String inviteId) throws Exception {
        return perform(userId, post("/api/trainer/invites/accept"),
            "{\"code\":\"%s\",\"inviteId\":\"%s\",\"confirmed\":true}".formatted(code, inviteId));
    }

    private JsonNode accepted(String userId, JsonNode invite) throws Exception {
        MockHttpServletResponse response = accept(userId, invite.path("code").asText(), invite.path("inviteId").asText());
        assertThat(response.getStatus()).isEqualTo(200);
        return json(response);
    }

    private MockHttpServletResponse inAnotherThread(Callable<MockHttpServletResponse> call) throws Exception {
        return race(List.of(call)).getFirst();
    }

    private List<MockHttpServletResponse> race(List<String> userIds, List<JsonNode> invites) throws Exception {
        List<Callable<MockHttpServletResponse>> calls = new ArrayList<>();
        for (int i = 0; i < userIds.size(); i++) {
            String userId = userIds.get(i);
            JsonNode invite = invites.get(i);
            calls.add(() -> accept(userId, invite.path("code").asText(), invite.path("inviteId").asText()));
        }
        return race(calls);
    }

    private List<MockHttpServletResponse> race(List<Callable<MockHttpServletResponse>> calls) throws Exception {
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
        for (Future<MockHttpServletResponse> future : futures) responses.add(future.get());
        return responses;
    }

    private MockHttpServletResponse perform(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        return perform(userId, request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private MockHttpServletResponse perform(String userId, MockHttpServletRequestBuilder request) throws Exception {
        CURRENT_USER.set(userId);
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private String statusOf(String trainerId, JsonNode invite) throws Exception {
        for (JsonNode listed : json(perform(trainerId, get("/api/trainer/invites")))) {
            if (listed.path("inviteId").equals(invite.path("inviteId"))) return listed.path("status").asText();
        }
        throw new AssertionError("invite is not listed");
    }

    private void expire(JsonNode invite) {
        jdbc.update("UPDATE trainer_invites SET expires_at = ? WHERE invite_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), invite.path("inviteId").asText());
    }

    private void purge(String userId) {
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), userId);
        assertThat(purger.purgeUser(userId, LocalDateTime.of(2100, 1, 1, 0, 0))).containsEntry("user_profiles", 1);
    }

    private int copiesOf(String memberId) {
        return count("routine_finals", "user_id", memberId);
    }

    /** Every link the member ever had, cut ones included. */
    private int linksOf(String memberId) {
        return count("trainer_links", "member_id", memberId);
    }

    private int count(String table, String column, String value) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
    }

    private String storedPayload(String finalId) {
        return jdbc.queryForObject("SELECT final_routine_payload FROM routine_finals WHERE routine_final_id = ?",
            String.class, finalId);
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsByteArray());
    }

    private String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
