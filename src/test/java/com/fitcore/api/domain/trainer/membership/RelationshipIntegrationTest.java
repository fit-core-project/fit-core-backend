package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.TestSecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 회원마다 트레이너 한 명, 일시 중지·재개·종료, 회원이 승인한 트레이너 변경을 실제 보안 필터와 API 로 확인한다. 모두 합성 자료다.
 *
 * <p>기본 격리 수준을 MariaDB 처럼 REPEATABLE READ 로 맞춘다. H2 기본값에서는 쓰기의 READ_COMMITTED 를 빠뜨려도 경합 테스트가
 * 통과한다. InnoDB 의 공유 잠금과 교착은 H2 로 확인할 수 없다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.help.enabled=true", "fit.trainer.sharing-enabled=true",
    "fit.trainer.pt.enabled=true", "fit.trainer.sharing-sweep-ms=86400000",
    "app.trainer.master.enabled=true", "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + RelationshipIntegrationTest.MASTER_SUBJECT,
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RelationshipIntegrationTest {
    static final String MASTER_SUBJECT = "synthetic-master-relationship-test";
    private static final String API = "/api/trainer/relationships";
    private static final String MEMBERS = "/api/trainer/members";
    private static final String SHARES = "/api/trainer/shares";
    private static final String COACHING = "/api/trainer/coaching";
    private static final String CONSENTS = "/api/trainer/privacy/consents/";
    private static final String NOTICE = ConsentPurpose.SERVICE.version();
    private static final String AGREE = "{\"confirmed\":true,\"noticeVersion\":\"" + NOTICE + "\"}";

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
    private PlatformTransactionManager transactionManager;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerMemberships memberships;
    @Autowired
    private RelationshipService service;

    private final ObjectMapper json = new ObjectMapper();
    private String admin;
    private String adminIdentity;
    private String trainerA;
    private String trainerB;
    private String member;

    @BeforeEach
    void setUp() throws Exception {
        admin = user("ADMIN", null);
        adminIdentity = uuid();
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            adminIdentity, admin, MASTER_SUBJECT);
        trainerA = trainer("코치A", 5);
        trainerB = trainer("코치B", 5);
        member = member("회원A");
    }

    // ---------------------------------------------------------------- 목록

    @Test
    void eachPartySeesTheRelationshipWithoutAnyUserId() throws Exception {
        String link = connect(trainerA, member);

        MockHttpServletResponse response = call(member, get(API));
        JsonNode mine = body(response, 200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(fields(mine)).containsExactly("role", "relationships", "transfers", "resumeNoticeVersion");
        assertThat(mine.path("role").asText()).isEqualTo("MEMBER");
        assertThat(mine.path("transfers")).isEmpty();
        assertThat(mine.path("resumeNoticeVersion").asText()).isEqualTo(NOTICE);
        JsonNode shown = mine.at("/relationships/0");
        assertThat(fields(shown)).containsExactly("linkId", "status", "partnerAlias", "startedAt", "pausedAt", "endedAt",
            "duplicate", "actions");
        assertShown(shown, link, "ACTIVE", "코치A", "PAUSE", "END");
        assertThat(Instant.parse(shown.path("startedAt").asText()))
            .isBetween(Instant.now().minusSeconds(120), Instant.now());

        JsonNode theirs = body(call(trainerA, get(API)), 200);
        assertThat(theirs.path("role").asText()).isEqualTo("TRAINER");
        assertThat(theirs.path("resumeNoticeVersion").isNull()).isTrue();
        assertShown(theirs.at("/relationships/0"), link, "ACTIVE", "회원A", "PAUSE", "END");
        assertThat(mine.toString() + theirs).doesNotContain(member, trainerA, "SECRET", "@fitcore.test");
        assertThat(body(call(trainerB, get(API)), 200).path("relationships")).isEmpty();
    }

    // ---------------------------------------------------------------- 일시 중지와 재개

    @Test
    void pausingClosesEveryReadAtOnceAndResumingRevivesOnlyTheConnection() throws Exception {
        String link = connect(trainerA, member);
        body(call(member, put(CONSENTS + "SENSITIVE"), "{\"version\":\"%s\",\"confirmed\":true}"
            .formatted(ConsentPurpose.SENSITIVE.version())), 200);
        String copy = acceptRoutine(link);
        String schedule = body(call(trainerA, post(schedules(link)),
            "{\"requestId\":\"%s\",\"copyId\":\"%s\",\"plannedDates\":[\"%s\"]}".formatted(uuid(), copy, nextWeek())), 201)
            .path("scheduleId").asText();
        String share = share(link);
        body(call(trainerA, post(comments(link, share)), "{\"requestId\":\"%s\",\"body\":\"SECRET\"}".formatted(uuid())), 201);
        body(call(member, put("/api/trainer/help/sharing/" + link),
            "{\"version\":\"2026-12-29.1\",\"bodyTrend\":true,\"nutritionTargets\":true}"), 200);
        body(call(trainerA, post(appointments(link)),
            "{\"date\":\"%s\",\"startTime\":\"10:00\",\"endTime\":\"11:00\"}".formatted(nextWeek())), 201);
        List<MockHttpServletRequestBuilder> forTrainer = List.of(get(SHARES + "/received/" + link),
            get(SHARES + "/received/" + link + "/" + share), get(comments(link, share)), get(schedules(link)),
            get(COACHING + "/links/" + link + "/threads"), get(booked(link)), get("/api/trainer/care/" + link));
        List<MockHttpServletRequestBuilder> forMember = List.of(get(SHARES + "/links/" + link), get(comments(link, share)),
            get(schedules(link)), get(booked(link)), get("/api/trainer/help/sharing/" + link));
        // 중지하기 전에는 모두 열려 있어야 나중에 닫혔다고 말할 수 있다.
        for (MockHttpServletRequestBuilder read : forTrainer) body(call(trainerA, read), 200);
        for (MockHttpServletRequestBuilder read : forMember) body(call(member, read), 200);
        assertThat(text(call(trainerA, get("/api/trainer/care")))).contains(link);

        JsonNode paused = body(call(trainerA, post(API + "/{id}/pause", link)), 200);

        assertShown(paused, link, "PAUSED", "회원A", "END");
        assertThat(Instant.parse(paused.path("pausedAt").asText())).isBetween(Instant.now().minusSeconds(60), Instant.now());
        assertThat(links.active(link)).isFalse();
        assertThat(memberships.approved(link)).isFalse();
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        assertDenied(trainerA, member);
        for (MockHttpServletRequestBuilder read : forTrainer) assertClosed(call(trainerA, read));
        for (MockHttpServletRequestBuilder read : forMember) assertClosed(call(member, read));
        assertThat(text(call(trainerA, get("/api/trainer/care")))).doesNotContain(link);
        for (String party : List.of(trainerA, member)) {
            assertThat(body(call(party, get("/api/trainer/links")), 200)).isEmpty();
            assertThat(body(call(party, get(COACHING + "/notices")), 200).path("items")).isEmpty();
        }
        assertThat(membership(trainerA).path("status").asText()).isEqualTo("PAUSED");
        assertThat(membership(trainerA).path("linkId").isNull()).isTrue();
        // 연결 행은 열린 채로 남고, 공유와 허락만 끝났다.
        assertThat(rows("trainer_links WHERE link_id = ? AND active_marker = 1 AND revoked_at IS NULL", link)).isOne();
        assertThat(rows("trainer_share_consents WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_shares WHERE link_id = ? AND ended_at IS NULL", link)).isZero();
        assertThat(rows("trainer_coaching_comments WHERE link_id = ? AND body IS NOT NULL", link)).isZero();
        assertThat(rows("trainer_coach_metric_grants WHERE link_id = ?", link)).isZero();

        assertShown(body(call(member, post(API + "/{id}/resume", link), AGREE), 200), link, "ACTIVE", "코치A", "PAUSE", "END");

        assertThat(links.active(link)).isTrue();
        assertThat(memberships.requireApprovedLink(trainerA, member)).isEqualTo(link);
        assertThat(membership(trainerA).path("linkId").asText()).isEqualTo(link);
        assertThat(body(call(trainerA, get(schedules(link))), 200).at("/schedules/0/scheduleId").asText()).isEqualTo(schedule);
        // 예약은 기록으로 남지만 되살아나지 않는다.
        JsonNode appointments = body(call(member, get(booked(link))), 200);
        assertThat(appointments.findValuesAsText("date")).containsExactly(nextWeek());
        assertThat(appointments.findValuesAsText("status")).containsExactly("CANCELLED");
        // 공유는 회원이 다시 동의하고 항목을 다시 승인해야 한다.
        assertThat(body(call(trainerA, get(SHARES + "/received/" + link)), 200)).isEmpty();
        assertClosed(call(trainerA, get(comments(link, share))));
        assertThat(body(call(member, get(SHARES + "/links/" + link + "/consent")), 200).path("granted").asBoolean(true))
            .isFalse();
        assertThat(body(call(member, get("/api/trainer/help/sharing/" + link)), 200).path("bodyTrend").asBoolean(true))
            .isFalse();
        assertThat(body(call(trainerA, get(SHARES + "/received/" + link + "/" + share(link))), 200)
            .at("/content/food/name").asText()).isEqualTo("SECRET-food");
    }

    @Test
    void eitherPartyPausesButOnlyTheMemberResumesAfterAgreeingAgain() throws Exception {
        String link = connect(trainerA, member);
        JsonNode paused = body(call(member, post(API + "/{id}/pause", link)), 200);
        assertShown(paused, link, "PAUSED", "코치A", "RESUME", "END");
        assertThat(body(call(member, post(API + "/{id}/pause", link)), 200)).isEqualTo(paused);
        assertThat(body(call(trainerA, post(API + "/{id}/pause", link)), 200).path("pausedAt")).isEqualTo(paused.path("pausedAt"));

        for (String refused : List.of("", "{", "{}", "{\"confirmed\":true}", "{\"noticeVersion\":\"" + NOTICE + "\"}",
            "{\"confirmed\":false,\"noticeVersion\":\"" + NOTICE + "\"}")) {
            assertThat(call(member, post(API + "/{id}/resume", link), refused).getStatus()).as(refused).isEqualTo(400);
        }
        assertError(call(member, post(API + "/{id}/resume", link), "{\"confirmed\":true,\"noticeVersion\":\"2020-01-01.1\"}"),
            409, "TRAINER_NOTICE_CHANGED");
        assertThat(call(trainerA, post(API + "/{id}/resume", link), AGREE).getStatus()).isEqualTo(403);
        assertThat(call(member("다른회원"), post(API + "/{id}/resume", link), AGREE).getStatus()).isEqualTo(404);
        assertThat(links.active(link)).isFalse();

        JsonNode resumed = body(call(member, post(API + "/{id}/resume", link), AGREE), 200);
        assertThat(resumed.path("pausedAt").isNull()).isTrue();
        assertThat(body(call(member, post(API + "/{id}/resume", link), AGREE), 200)).isEqualTo(resumed);
        assertThat(links.active(link)).isTrue();
    }

    @Test
    void aPausedMemberCannotBeApprovedOrGivenAnythingByTheSameTrainer() throws Exception {
        String application = apply(trainerA, member);
        String link = approved(trainerA, application);
        pause(link);

        assertError(approve(trainerA, application), 409, "TRAINER_RELATIONSHIP_PAUSED");
        assertError(call(trainerA, post(MEMBERS + "/{id}/reject", application)), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        JsonNode invite = invite();
        // 연결이 없는 회원과 똑같이 거절한다.
        assertThat(accept(invite).getStatus()).isEqualTo(403);
        assertThat(rows("routine_finals WHERE user_id = ?", member)).isZero();
        // 새 코드를 써도 새 신청이 생기지 않는다.
        assertThat(apply(trainerA, member)).isEqualTo(application);
        assertThat(rows("trainer_memberships WHERE member_id = ?", member)).isOne();
        assertThat(links.active(link)).isFalse();

        resume(link);
        body(accept(invite), 200);
        assertThat(approved(trainerA, application)).isEqualTo(link);
    }

    // ---------------------------------------------------------------- 정원

    @Test
    void pausingFreesTheSeatAndResumingNeedsOneAgain() throws Exception {
        String trainer = trainer("코치", 1);
        String link = connect(trainer, member);
        String other = member(null);
        String waiting = apply(trainer, other);
        assertError(approve(trainer, waiting), 409, "TRAINER_CAPACITY_FULL");

        pause(link);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(1, 0, 1));
        String otherLink = approved(trainer, waiting);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(1, 1, 0));

        assertError(call(member, post(API + "/{id}/resume", link), AGREE), 409, "TRAINER_CAPACITY_FULL");
        assertThat(links.active(link)).isFalse();
        assertThat(rows("trainer_links WHERE link_id = ? AND paused_at IS NOT NULL AND active_marker = 1", link)).isOne();

        body(call(other, post(API + "/{id}/end", otherLink)), 200);
        resume(link);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(1, 1, 0));
    }

    @Test
    void aCapacityCutDuringThePauseHoldsAndNeverGoesBelowTheActiveOnes() throws Exception {
        String trainer = trainer("코치", 2);
        String link = connect(trainer, member);
        String other = member(null);
        connect(trainer, other);
        assertCapacityRefused(trainer, 1);

        pause(link);
        setCapacity(trainer, 1);
        assertError(call(member, post(API + "/{id}/resume", link), AGREE), 409, "TRAINER_CAPACITY_FULL");
        setCapacity(trainer, 2);
        resume(link);
        assertCapacityRefused(trainer, 1);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(2, 2, 0));
    }

    @Test
    void resumingAndApprovingAtOnceShareTheLastSeat() throws Exception {
        String trainer = trainer("코치", 1);
        String link = connect(trainer, member);
        pause(link);
        String waiting = apply(trainer, member(null));

        assertThat(race(() -> call(member, post(API + "/{id}/resume", link), AGREE), () -> approve(trainer, waiting)))
            .containsExactlyInAnyOrder(200, 409);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(1, 1, 0));
    }

    @Test
    void resumingAndCuttingTheCapacityAtOnceNeverExceedsIt() throws Exception {
        String trainer = trainer("코치", 2);
        String link = connect(trainer, member);
        connect(trainer, member(null));
        pause(link);

        List<Integer> statuses = race(() -> call(member, post(API + "/{id}/resume", link), AGREE), () -> {
            MockHttpServletResponse result = new MockHttpServletResponse();
            try {
                setCapacity(trainer, 1);
            } catch (MembershipException e) {
                result.setStatus(e.getStatus().value());
            }
            return result;
        });

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        Capacity capacity = memberships.capacity(trainer);
        assertThat(capacity.activeCount()).isLessThanOrEqualTo(capacity.maxMembers());
    }

    // ---------------------------------------------------------------- 종료

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void endingKeepsWhatTheMemberRecordedAndCannotBeUndone(boolean pausedFirst) throws Exception {
        String application = apply(trainerA, member);
        String link = approved(trainerA, application);
        String copy = acceptRoutine(link);
        String diet = diet();
        if (pausedFirst) pause(link);
        Map<String, Object> recorded = jdbc.queryForMap("SELECT * FROM diet_logs WHERE id = ?", diet);

        JsonNode ended = body(call(member, post(API + "/{id}/end", link)), 200);

        assertShown(ended, link, "ENDED", "코치A");
        assertThat(ended.path("pausedAt").isNull()).isTrue();
        assertThat(Instant.parse(ended.path("endedAt").asText())).isBetween(Instant.now().minusSeconds(60), Instant.now());
        assertThat(body(call(member, post(API + "/{id}/end", link)), 200)).isEqualTo(ended);
        // 끝난 회원의 별칭은 트레이너에게 주지 않는다.
        assertShown(body(call(trainerA, post(API + "/{id}/end", link)), 200), link, "ENDED", "회원");
        assertThat(jdbc.queryForMap("SELECT * FROM diet_logs WHERE id = ?", diet)).isEqualTo(recorded);
        body(call(member, get("/api/routines/finals/{id}", copy)), 200);

        assertError(call(member, post(API + "/{id}/resume", link), AGREE), 409, "TRAINER_RELATIONSHIP_ENDED");
        for (String party : List.of(member, trainerA)) {
            assertError(call(party, post(API + "/{id}/pause", link)), 409, "TRAINER_RELATIONSHIP_ENDED");
        }
        assertError(approve(trainerA, application), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertThat(links.active(link)).isFalse();
        assertThat(memberships.capacity(trainerA).activeCount()).isZero();
        assertThat(connect(trainerA, member)).isNotEqualTo(link);
    }

    @Test
    void theExistingDisconnectAlsoEndsAPausedRelationship() throws Exception {
        String link = connect(trainerA, member);
        pause(link);
        assertThat(call(trainerA, delete("/api/trainer/links/{id}", link)).getStatus()).isEqualTo(204);
        assertThat(relationship(member, link).path("status").asText()).isEqualTo("ENDED");
        connect(trainerB, member);
    }

    @Test
    void withdrawingConsentWhilePausedEndsItAndAgreeingAgainRevivesNothing() throws Exception {
        String link = connect(trainerA, member);
        pause(link);
        assertThat(call(member, delete(CONSENTS + "SERVICE")).getStatus()).isEqualTo(200);
        agreeToService(member);
        assertThat(relationship(member, link).path("status").asText()).isEqualTo("ENDED");
        assertError(call(member, post(API + "/{id}/resume", link), AGREE), 409, "TRAINER_RELATIONSHIP_ENDED");
    }

    // ---------------------------------------------------------------- 회원마다 트레이너 한 명

    @Test
    void aSecondTrainerIsRefusedUntilTheFirstRelationshipEnds() throws Exception {
        String link = connect(trainerA, member);
        String second = apply(trainerB, member);
        assertError(approve(trainerB, second), 409, "TRAINER_MEMBER_HAS_TRAINER");
        // 중지한 트레이너도 이 회원의 트레이너다. 중지가 조용한 변경이 되지 않는다.
        pause(link);
        assertError(approve(trainerB, second), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertThat(rows("trainer_links WHERE member_id = ?", member)).isOne();
        assertThat(memberships.capacity(trainerB).activeCount()).isZero();
        assertThat(relationship(member, link).path("status").asText()).isEqualTo("PAUSED");

        body(call(member, post(API + "/{id}/end", link)), 200);
        String newLink = approved(trainerB, second);
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerB);
        assertThat(links.active(newLink)).isTrue();
    }

    @Test
    void severalTrainersApprovingAtOnceLeaveTheMemberWithOne() throws Exception {
        for (int round = 0; round < 5; round++) {
            String someone = member(null);
            String first = apply(trainerA, someone);
            String second = apply(trainerB, someone);
            setCapacity(trainerA, 50);
            setCapacity(trainerB, 50);
            assertThat(race(() -> approve(trainerA, first), () -> approve(trainerB, second)))
                .containsExactlyInAnyOrder(200, 409);
            assertThat(memberships.approvedTrainerIds(someone)).hasSize(1);
            assertThat(rows("trainer_links WHERE member_id = ?", someone)).isOne();
        }
    }

    @Test
    void otherModulesCanAskForTheSameRuleInsideTheirOwnTransaction() throws Exception {
        connect(trainerA, member);
        assertThatThrownBy(() -> memberships.requireNoOtherTrainer(trainerB, member))
            .isInstanceOf(IllegalTransactionStateException.class);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> transaction.executeWithoutResult(
            status -> memberships.requireNoOtherTrainer(trainerB, member)))
            .isInstanceOfSatisfying(MembershipException.class,
                e -> assertThat(e.getCode()).isEqualTo("TRAINER_MEMBER_HAS_TRAINER"));
        transaction.executeWithoutResult(status -> memberships.requireNoOtherTrainer(trainerA, member));
    }

    // ---------------------------------------------------------------- 트레이너 변경

    @Test
    void theMembersApprovalExchangesTheTrainersInOneStep() throws Exception {
        String old = connect(trainerA, member);
        String share = share(old);
        String application = apply(trainerB, member);
        JsonNode waiting = body(call(member, get(API)), 200).path("transfers");
        assertThat(waiting).hasSize(1);
        assertThat(fields(waiting.get(0)))
            .containsExactly("applicationId", "partnerAlias", "fromLinkId", "fromAlias", "status");
        assertTransfer(waiting.get(0), application, old, "APPROVAL_REQUIRED");
        assertThat(body(call(trainerB, get(API)), 200).path("transfers")).isEmpty();
        assertError(approve(trainerB, application), 409, "TRAINER_MEMBER_HAS_TRAINER");

        assertTransfer(body(transfer(application, old), 200), application, old, "APPROVED");
        assertTransfer(body(transfer(application, old), 200), application, old, "APPROVED");
        assertTransfer(body(call(member, get(API)), 200).at("/transfers/0"), application, old, "APPROVED");
        // 회원의 승인만으로는 아무것도 바뀌지 않는다.
        assertThat(links.active(old)).isTrue();
        body(call(trainerA, get(SHARES + "/received/" + old + "/" + share)), 200);

        String fresh = approved(trainerB, application);

        assertThat(links.active(old)).isFalse();
        assertThat(links.active(fresh)).isTrue();
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerB);
        assertThat(memberships.capacity(trainerA).activeCount()).isZero();
        assertClosed(call(trainerA, get(SHARES + "/received/" + old + "/" + share)));
        assertThat(rows("trainer_shares WHERE link_id = ? AND ended_at IS NULL", old)).isZero();
        assertThat(body(call(trainerB, get(SHARES + "/received/" + fresh)), 200)).isEmpty();
        JsonNode after = body(call(member, get(API)), 200);
        assertThat(after.path("transfers")).isEmpty();
        assertThat(after.path("relationships").findValuesAsText("linkId")).containsExactly(fresh, old);
        assertThat(after.path("relationships").findValuesAsText("status")).containsExactly("ACTIVE", "ENDED");
        assertError(call(member, delete(API + "/transfers/{id}", application)), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertThat(rows("diet_logs WHERE user_id = ?", member)).isOne();
    }

    @Test
    void aFailedExchangeLeavesTheOldRelationshipAsItWas() throws Exception {
        String full = trainer("꽉찬코치", 1);
        connect(full, member(null));
        String old = connect(trainerA, member);
        String share = share(old);
        String application = apply(full, member);
        body(transfer(application, old), 200);

        assertError(approve(full, application), 409, "TRAINER_CAPACITY_FULL");

        assertThat(links.active(old)).isTrue();
        body(call(trainerA, get(SHARES + "/received/" + old + "/" + share)), 200);
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerA);
        // 승인은 남아 있어 자리가 나면 이어서 바꿀 수 있다.
        setCapacity(full, 2);
        approved(full, application);
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(full);
    }

    @Test
    void aPausedTrainerCanBeExchangedToo() throws Exception {
        String old = connect(trainerA, member);
        pause(old);
        String application = apply(trainerB, member);
        body(transfer(application, old), 200);
        approved(trainerB, application);
        assertThat(relationship(member, old).path("status").asText()).isEqualTo("ENDED");
        assertError(call(member, post(API + "/{id}/resume", old), AGREE), 409, "TRAINER_RELATIONSHIP_ENDED");
    }

    @Test
    void anApprovalCoversOnlyTheRelationshipItNamesAndCanBeTakenBack() throws Exception {
        String old = connect(trainerA, member);
        String application = apply(trainerB, member);
        body(transfer(application, old), 200);
        for (int i = 0; i < 2; i++) {
            assertThat(call(member, delete(API + "/transfers/{id}", application)).getStatus()).isEqualTo(204);
        }
        assertError(approve(trainerB, application), 409, "TRAINER_MEMBER_HAS_TRAINER");

        // 승인한 뒤에 트레이너가 바뀌었다면 새 트레이너까지 끝내도 된다는 뜻은 아니다.
        body(transfer(application, old), 200);
        body(call(member, post(API + "/{id}/end", old)), 200);
        String current = connect(trainer("코치C", 5), member);
        assertError(approve(trainerB, application), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertError(transfer(application, old), 409, "TRAINER_TRANSFER_CHANGED");
        assertTransfer(body(call(member, get(API)), 200).at("/transfers/0"), application, current, "APPROVAL_REQUIRED", "코치C");
        assertThat(links.active(current)).isTrue();
    }

    @Test
    void onlyTheMemberApprovesAChangeOfTheirOwnWaitingApplication() throws Exception {
        String old = connect(trainerA, member);
        String application = apply(trainerB, member);
        String stranger = member("다른회원");
        String foreign = connect(trainerA, stranger);

        for (String refused : List.of("{", "{}", transferBody(application, old).replace("true", "false"),
            transferBody(application, "x"), transferBody("x", old), "{\"applicationId\":\"" + application + "\",\"confirmed\":true}")) {
            assertThat(call(member, post(API + "/transfers"), refused).getStatus()).as(refused).isEqualTo(400);
        }
        assertThat(call(stranger, post(API + "/transfers"), transferBody(application, foreign)).getStatus()).isEqualTo(404);
        assertThat(call(stranger, delete(API + "/transfers/{id}", application)).getStatus()).isEqualTo(404);
        for (String other : List.of(trainerA, trainerB, admin)) {
            assertThat(call(other, post(API + "/transfers"), transferBody(application, old)).getStatus()).isEqualTo(403);
            assertThat(call(other, delete(API + "/transfers/{id}", application)).getStatus()).isEqualTo(403);
        }
        assertThat(transfer(uuid(), old).getStatus()).isEqualTo(404);
        // 남의 연결인지 없는 연결인지 알려 주지 않는다.
        for (String wrong : List.of(foreign, uuid())) {
            assertError(transfer(application, wrong), 409, "TRAINER_TRANSFER_CHANGED");
        }
        assertThat(call(member, delete(MEMBERS + "/applications/{id}", application)).getStatus()).isEqualTo(204);
        assertError(transfer(application, old), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertThat(links.active(old)).isTrue();
        assertThat(links.active(foreign)).isTrue();
    }

    @Test
    void oneApprovedChangeWinsWhenTwoNewTrainersAcceptAtOnce() throws Exception {
        String old = connect(trainerA, member);
        String trainerC = trainer("코치C", 5);
        String first = apply(trainerB, member);
        String second = apply(trainerC, member);
        body(transfer(first, old), 200);
        body(transfer(second, old), 200);

        assertThat(race(() -> approve(trainerB, first), () -> approve(trainerC, second)))
            .containsExactlyInAnyOrder(200, 409);

        assertThat(links.active(old)).isFalse();
        assertThat(memberships.approvedTrainerIds(member)).hasSize(1).doesNotContain(trainerA);
    }

    @Test
    void anExchangeRacingWithResumeOrEndLeavesOnlyTheNewTrainer() throws Exception {
        for (String action : List.of("resume", "pause", "end")) {
            String someone = member(null);
            String old = connect(trainerA, someone);
            if ("resume".equals(action)) pause(old);
            String application = apply(trainerB, someone);
            body(call(someone, post(API + "/transfers"), transferBody(application, old)), 200);

            List<Integer> statuses = race(() -> approve(trainerB, application),
                () -> call(someone, post(API + "/{id}/" + action, old), AGREE));

            assertThat(statuses.get(0)).as(action).isEqualTo(200);
            assertThat(statuses.get(1)).as(action).isIn(200, 409);
            assertThat(links.active(old)).as(action).isFalse();
            assertThat(rows("trainer_links WHERE link_id = ? AND active_marker IS NULL AND revoked_at IS NOT NULL", old)).isOne();
            assertThat(memberships.approvedTrainerIds(someone)).as(action).containsExactly(trainerB);
        }
    }

    // ---------------------------------------------------------------- 예전부터 트레이너가 여럿인 회원

    @Test
    void earlierDuplicatesAreKeptAndShownAndOnlyBlockMore() throws Exception {
        String first = connect(trainerA, member);
        String second = ApprovedLinkFixture.earlierTrainer(jdbc, trainerB, member);
        String trainerC = trainer("코치C", 5);
        String third = apply(trainerC, member);

        assertThat(memberships.approvedTrainerIds(member)).containsExactlyInAnyOrder(trainerA, trainerB);
        JsonNode mine = body(call(member, get(API)), 200);
        assertThat(mine.path("relationships").findValuesAsText("linkId")).containsExactlyInAnyOrder(first, second);
        assertThat(mine.path("relationships").findValuesAsText("duplicate")).containsOnly("true");
        assertThat(mine.at("/transfers/0/fromLinkId").isNull()).isTrue();
        assertThat(mine.at("/transfers/0/status").asText()).isEqualTo("APPROVAL_REQUIRED");
        // 트레이너에게 다른 트레이너가 있다고 알리지 않는다.
        assertThat(relationship(trainerA, first).path("duplicate").asBoolean(true)).isFalse();

        assertError(approve(trainerC, third), 409, "TRAINER_MEMBER_HAS_TRAINER");
        for (String one : List.of(first, second)) {
            assertError(transfer(third, one), 409, "TRAINER_TRANSFER_CHANGED");
        }
        assertShown(body(call(member, post(API + "/{id}/pause", first)), 200), first, "PAUSED", "코치A", true, "END");
        assertError(call(member, post(API + "/{id}/resume", first), AGREE), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertThat(links.active(second)).isTrue();

        body(call(member, post(API + "/{id}/end", second)), 200);
        assertShown(relationship(member, first), first, "PAUSED", "코치A", "RESUME", "END");
        resume(first);
        body(transfer(third, first), 200);
        approved(trainerC, third);
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainerC);
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void strangersAndMalformedIdsLookUnknownAndOtherRolesAreRefused() throws Exception {
        String link = connect(trainerA, member);
        String stranger = member("다른회원");
        for (String action : List.of("pause", "resume", "end")) {
            // MockMvc 는 같은 스레드의 앞 요청에 쓴 로그인을 이어서 쓴다.
            TestSecurityContextHolder.clearContext();
            assertThat(mockMvc.perform(post(API + "/{id}/" + action, link)).andReturn().getResponse().getStatus())
                .isEqualTo(401);
            assertThat(call(stranger, post(API + "/{id}/" + action, link), AGREE).getStatus()).isEqualTo(404);
            for (String unknown : List.of(uuid(), "x", link.toUpperCase(), link + " ")) {
                assertThat(call(member, post(API + "/{id}/" + action, unknown), AGREE).getStatus()).as(unknown).isEqualTo(404);
            }
        }
        for (String action : List.of("pause", "end")) {
            assertThat(call(trainerB, post(API + "/{id}/" + action, link)).getStatus()).isEqualTo(404);
        }
        TestSecurityContextHolder.clearContext();
        assertThat(mockMvc.perform(get(API)).andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(call(admin, get(API)).getStatus()).isEqualTo(403);
        assertThat(call(admin, post(API + "/{id}/pause", link)).getStatus()).isEqualTo(403);
        assertThat(call(admin, post(API + "/{id}/end", link)).getStatus()).isEqualTo(404);
        assertThat(links.active(link)).isTrue();

        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(JwtFilter.DEMO_USER_ID, null, List.of()));
        try {
            for (Runnable request : List.<Runnable>of(service::list, () -> service.pause(link), () -> service.end(link))) {
                assertThatThrownBy(request::run).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // ---------------------------------------------------------------- 요청

    private void pause(String link) throws Exception {
        String party = jdbc.queryForObject("SELECT member_id FROM trainer_links WHERE link_id = ?", String.class, link);
        assertThat(body(call(party, post(API + "/{id}/pause", link)), 200).path("status").asText()).isEqualTo("PAUSED");
    }

    private void resume(String link) throws Exception {
        assertThat(body(call(member, post(API + "/{id}/resume", link), AGREE), 200).path("status").asText())
            .isEqualTo("ACTIVE");
    }

    private MockHttpServletResponse transfer(String application, String from) throws Exception {
        return call(member, post(API + "/transfers"), transferBody(application, from));
    }

    private static String transferBody(String application, String from) {
        return "{\"applicationId\":\"%s\",\"fromLinkId\":\"%s\",\"confirmed\":true}".formatted(application, from);
    }

    private String connect(String trainer, String someone) throws Exception {
        return approved(trainer, apply(trainer, someone));
    }

    private String apply(String trainer, String someone) throws Exception {
        String code = body(call(trainer, post(MEMBERS + "/code")), 200).path("code").asText();
        return body(call(someone, post(MEMBERS + "/applications"), "{\"code\":\"%s\"}".formatted(code)), 200)
            .path("applicationId").asText();
    }

    private MockHttpServletResponse approve(String trainer, String application) throws Exception {
        return call(trainer, post(MEMBERS + "/{id}/approve", application));
    }

    private String approved(String trainer, String application) throws Exception {
        JsonNode result = body(approve(trainer, application), 200);
        assertThat(result.path("status").asText()).isEqualTo("ACTIVE");
        return result.path("linkId").asText();
    }

    private JsonNode membership(String trainer) throws Exception {
        return body(call(trainer, get(MEMBERS)), 200).get(0);
    }

    private JsonNode relationship(String party, String link) throws Exception {
        for (JsonNode listed : body(call(party, get(API)), 200).path("relationships")) {
            if (listed.path("linkId").asText().equals(link)) return listed;
        }
        throw new AssertionError("relationship is not listed");
    }

    private static String schedules(String link) {
        return COACHING + "/links/" + link + "/schedules";
    }

    private static String comments(String link, String share) {
        return COACHING + "/links/" + link + "/shares/" + share + "/comments";
    }

    private static String appointments(String link) {
        return "/api/trainer/pt/links/" + link + "/appointments";
    }

    private static String booked(String link) {
        return appointments(link) + "?from=" + nextWeek() + "&to=" + nextWeek();
    }

    private static String nextWeek() {
        return LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(7).toString();
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request, String content)
        throws Exception {
        return call(userId, request.contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        // 같은 요청을 다른 계정으로 다시 보낼 수 있게 헤더는 요청마다 새로 붙인다.
        return mockMvc.perform(request.with(sent -> {
            sent.removeHeader(JwtFilter.AUTHORIZATION_HEADER);
            sent.addHeader(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token);
            return sent;
        })).andReturn().getResponse();
    }

    @SafeVarargs
    private static List<Integer> race(Callable<MockHttpServletResponse>... tasks) throws Exception {
        CyclicBarrier start = new CyclicBarrier(tasks.length);
        List<Future<Integer>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.length)) {
            for (Callable<MockHttpServletResponse> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return task.call().getStatus();
                }));
            }
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> future : futures) statuses.add(future.get());
        return statuses;
    }

    // ---------------------------------------------------------------- 확인

    private void assertShown(JsonNode shown, String link, String status, String alias, String... actions) {
        assertShown(shown, link, status, alias, false, actions);
    }

    private void assertShown(JsonNode shown, String link, String status, String alias, boolean duplicate, String... actions) {
        assertThat(shown.path("linkId").asText()).isEqualTo(link);
        assertThat(shown.path("status").asText()).isEqualTo(status);
        assertThat(shown.path("partnerAlias").asText()).isEqualTo(alias);
        assertThat(shown.path("duplicate").asBoolean(!duplicate)).isEqualTo(duplicate);
        assertThat(shown.path("pausedAt").isNull()).isEqualTo(!"PAUSED".equals(status));
        assertThat(shown.path("endedAt").isNull()).isEqualTo(!"ENDED".equals(status));
        assertThat(shown.path("actions").valueStream().map(JsonNode::asText)).containsExactly(actions);
    }

    private void assertTransfer(JsonNode shown, String application, String from, String status) {
        assertTransfer(shown, application, from, status, "코치A");
    }

    private void assertTransfer(JsonNode shown, String application, String from, String status, String fromAlias) {
        assertThat(shown.path("applicationId").asText()).isEqualTo(application);
        assertThat(shown.path("partnerAlias").asText()).isEqualTo("코치B");
        assertThat(shown.path("fromLinkId").asText()).isEqualTo(from);
        assertThat(shown.path("fromAlias").asText()).isEqualTo(fromAlias);
        assertThat(shown.path("status").asText()).isEqualTo(status);
    }

    private void assertClosed(MockHttpServletResponse response) {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(404);
        assertThat(text(response)).doesNotContain("SECRET", "회원A");
    }

    private void assertDenied(String trainer, String someone) {
        assertThatThrownBy(() -> memberships.requireApprovedLink(trainer, someone))
            .isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
    }

    private void assertCapacityRefused(String trainer, int max) {
        assertThatThrownBy(() -> setCapacity(trainer, max)).isInstanceOfSatisfying(MembershipException.class,
            e -> assertThat(e.getCode()).isEqualTo("TRAINER_CAPACITY_BELOW_ACTIVE"));
    }

    private void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(body(response, status).path("code").asText()).isEqualTo(code);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private static List<String> fields(JsonNode node) {
        return node.properties().stream().map(Map.Entry::getKey).toList();
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private int rows(String fromWhere, String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fromWhere, Integer.class, id);
    }

    // ---------------------------------------------------------------- 준비

    private String trainer(String nickname, int maxMembers) {
        String trainer = user("TRAINER", nickname);
        setCapacity(trainer, maxMembers);
        return trainer;
    }

    private String member(String nickname) throws Exception {
        String someone = user("MEMBER", nickname);
        agreeToService(someone);
        return someone;
    }

    private void agreeToService(String someone) throws Exception {
        body(call(someone, put(CONSENTS + "SERVICE"), "{\"version\":\"%s\",\"confirmed\":true}".formatted(NOTICE)), 200);
    }

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").name("SECRET name")
            .nickname(nickname).status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    /** 로그인한 소유자 관리자가 정한다. */
    private void setCapacity(String trainer, int maxMembers) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(admin).orElseThrow(), Map.of(), adminIdentity), null, List.of()));
        try {
            memberships.setCapacity(admin, trainer, maxMembers);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String diet() {
        String id = uuid();
        jdbc.update("INSERT INTO diet_logs (id, user_id, log_date, meal_type, food_name, kcal, source)"
            + " VALUES (?, ?, ?, 'lunch', 'SECRET-food', 300, 'manual')", id, member, LocalDate.of(2026, 12, 1));
        return id;
    }

    private String share(String link) throws Exception {
        body(call(member, put(CONSENTS + "SENSITIVE"), "{\"version\":\"%s\",\"confirmed\":true}"
            .formatted(ConsentPurpose.SENSITIVE.version())), 200);
        String item = diet();
        String consent = SHARES + "/links/" + link + "/consent";
        String notice = body(call(member, get(consent)), 200).path("noticeVersion").asText();
        body(call(member, put(consent), "{\"noticeVersion\":\"%s\",\"confirmed\":true}".formatted(notice)), 200);
        String hash = body(call(member, post(SHARES + "/preview"),
            "{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\"}".formatted(link, item)), 200)
            .path("previewHash").asText();
        return body(call(member, post(SHARES), ("{\"linkId\":\"%s\",\"itemType\":\"DIET\",\"itemId\":\"%s\","
            + "\"previewHash\":\"%s\",\"noticeVersion\":\"%s\",\"confirmed\":true}").formatted(link, item, hash, notice)), 200)
            .path("shareId").asText();
    }

    private JsonNode invite() throws Exception {
        return body(call(trainerA, post("/api/trainer/invites"), "{\"routineFinalId\":\"%s\"}".formatted(routine(trainerA))), 200);
    }

    private MockHttpServletResponse accept(JsonNode invite) throws Exception {
        return call(member, post("/api/trainer/invites/accept"), "{\"code\":\"%s\",\"inviteId\":\"%s\",\"confirmed\":true}"
            .formatted(invite.path("code").asText(), invite.path("inviteId").asText()));
    }

    private String acceptRoutine(String link) throws Exception {
        JsonNode accepted = body(accept(invite()), 200);
        assertThat(accepted.path("linkId").asText()).isEqualTo(link);
        return accepted.at("/routine/routineFinalId").asText();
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

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
