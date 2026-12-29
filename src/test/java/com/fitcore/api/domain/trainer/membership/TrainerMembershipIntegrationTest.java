package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.link.entity.TrainerLinkEntity;
import com.fitcore.api.domain.trainer.link.repository.TrainerLinkRepository;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 트레이너 둘과 회원 둘로 실제 보안 필터 체인, 역할 판단, V20 스키마를 함께 확인한다. 모든 식별자는 합성 값이다.
 * 역할과 정지는 DB 값을 바꾸고 epoch 를 올려 흉내 낸다. 기존 토큰은 살아 있으므로 epoch 검사만으로 막히는지 볼 수 있다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + TrainerMembershipIntegrationTest.MASTER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainerMembershipIntegrationTest {
    static final String MASTER_SUBJECT = "synthetic-master-membership-test";
    private static final String BASE = "/api/trainer/members";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private com.fitcore.api.domain.trainer.privacy.PrivacyConsentService privacy;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerLinkRepository linkRepository;
    @Autowired
    private TrainerMemberships memberships;
    @Autowired
    private WithdrawnUserDataPurger purger;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String admin;
    private String adminIdentity;
    private String trainerA;
    private String trainerB;
    private String memberA;
    private String memberB;

    @BeforeEach
    void setUp() {
        admin = user("ADMIN", null);
        adminIdentity = UUID.randomUUID().toString();
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            adminIdentity, admin, MASTER_SUBJECT);
        trainerA = user("TRAINER", "코치A");
        trainerB = user("TRAINER", null);
        memberA = user("MEMBER", "회원A");
        memberB = user("MEMBER", null);
    }

    // ---------------------------------------------------------------- 정상 흐름

    @Test
    void onlyTheTrainersApprovalCreatesALinkAndRepeatingItChangesNothing() throws Exception {
        setCapacity(trainerA, 2);
        MockHttpServletResponse issued = call(trainerA, post(BASE + "/code"));
        assertThat(issued.getStatus()).isEqualTo(200);
        assertThat(issued.getHeader("Cache-Control")).isEqualTo("no-store");
        String code = json(issued).path("code").asText();
        assertThat(code).hasSize(16);
        assertThat(Instant.parse(json(issued).path("expiresAt").asText()))
            .isBetween(Instant.now().plusSeconds(86_300), Instant.now().plusSeconds(86_401));
        assertThat(jdbc.queryForList("SELECT * FROM trainer_member_codes WHERE trainer_id = ?", trainerA).toString())
            .doesNotContain(code);

        MockHttpServletResponse applied = apply(memberA, code);
        assertThat(applied.getStatus()).isEqualTo(200);
        assertThat(applied.getHeader("Cache-Control")).isEqualTo("no-store");
        JsonNode pending = json(applied);
        List<String> fields = new ArrayList<>();
        pending.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("applicationId", "status", "partnerAlias", "linkId", "createdAt");
        assertThat(pending.path("status").asText()).isEqualTo("PENDING");
        assertThat(pending.path("partnerAlias").asText()).isEqualTo("코치A");
        assertThat(pending.path("linkId").isNull()).isTrue();
        assertThat(Instant.parse(pending.path("createdAt").asText())).isBeforeOrEqualTo(Instant.now());
        assertThat(count("trainer_links", "trainer_id", trainerA)).isZero();
        assertThat(memberships.approvedTrainerIds(memberA)).isEmpty();
        assertDenied(trainerA, memberA);

        MockHttpServletResponse decided = approve(trainerA, pending.path("applicationId").asText());
        assertThat(decided.getStatus()).isEqualTo(200);
        assertThat(decided.getHeader("Cache-Control")).isEqualTo("no-store");
        JsonNode active = json(decided);
        String linkId = active.path("linkId").asText();
        assertThat(active.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(active.path("partnerAlias").asText()).isEqualTo("회원A");
        assertThat(memberships.approved(linkId)).isTrue();
        assertThat(memberships.requireApprovedLink(trainerA, memberA)).isEqualTo(linkId);
        assertThat(memberships.approvedTrainerIds(memberA)).containsExactly(trainerA);

        assertThat(json(approve(trainerA, active.path("applicationId").asText()))).isEqualTo(active);
        assertThat(count("trainer_links", "trainer_id", trainerA)).isEqualTo(1);
        assertThat(memberships.capacity(trainerA)).isEqualTo(new Capacity(2, 1, 1));

        String everything = text(applied) + text(decided) + text(call(trainerA, get(BASE)))
            + text(call(memberA, get(BASE + "/applications")));
        assertThat(everything).doesNotContain(trainerA, memberA, "SECRET", "@fitcore.test", code);
    }

    @Test
    void aliasesFallBackToNeutralNamesAndCannotHideCharacters() throws Exception {
        setCapacity(trainerB, 2);
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", "가\u202E나\n다", memberA);
        pending(trainerB, memberA);
        pending(trainerB, memberB);

        assertThat(json(call(memberB, get(BASE + "/applications"))).get(0).path("partnerAlias").asText())
            .isEqualTo("트레이너");
        assertThat(json(call(trainerB, get(BASE))).findValuesAsText("partnerAlias"))
            .containsExactlyInAnyOrder("가 나 다", "회원");
    }

    // ---------------------------------------------------------------- 정원

    @Test
    void capacityIsRequiredBoundedAuditedAndNeverBelowTheActiveCount() throws Exception {
        JsonNode unset = json(call(trainerA, get(BASE + "/capacity")));
        assertThat(unset.path("maxMembers").isNull()).isTrue();
        assertThat(unset.path("remaining").asInt(-1)).isZero();
        String first = pending(trainerA, memberA);
        String second = pending(trainerA, memberB);
        assertError(approve(trainerA, first), 409, "TRAINER_CAPACITY_NOT_SET");

        for (int invalid : new int[] {-1, 0, 10_001}) {
            assertRefused(() -> setCapacity(trainerA, invalid), "TRAINER_CAPACITY_INVALID");
        }
        assertRefused(() -> setCapacity(memberA, 5), "TRAINER_NOT_ACTIVE");
        assertRefused(() -> setCapacity("missing", 5), "TRAINER_NOT_ACTIVE");
        assertThat(capacityHistory(trainerA)).isEmpty();

        setCapacity(trainerA, 1);
        assertThat(approve(trainerA, first).getStatus()).isEqualTo(200);
        assertError(approve(trainerA, second), 409, "TRAINER_CAPACITY_FULL");
        setCapacity(trainerA, 3);
        assertThat(approve(trainerA, second).getStatus()).isEqualTo(200);

        assertRefused(() -> setCapacity(trainerA, 1), "TRAINER_CAPACITY_BELOW_ACTIVE");
        setCapacity(trainerA, 2);
        setCapacity(trainerA, 2);
        assertThat(capacityHistory(trainerA)).containsExactly("null>1", "1>3", "3>2");
        assertThat(memberships.capacity(trainerA)).isEqualTo(new Capacity(2, 2, 0));
        // 정원이 차 있어도 이미 승인한 신청의 재요청은 그대로 성공한다.
        assertThat(approve(trainerA, first).getStatus()).isEqualTo(200);
    }

    @Test
    void onlyTheSignedInOwnerAdminCanSetCapacity() {
        assertThatThrownBy(() -> memberships.setCapacity(admin, trainerA, 5)).isInstanceOf(AccountAccessException.class);
        for (String other : List.of(trainerA, memberA)) {
            assertThatThrownBy(() -> signedIn(other, null, () -> memberships.setCapacity(other, trainerA, 5)))
                .isInstanceOf(AccountAccessException.class);
            // 다른 사람의 관리자 ID 를 넘겨도 로그인한 본인이 아니면 거부한다.
            assertThatThrownBy(() -> signedIn(other, adminIdentity, () -> memberships.setCapacity(admin, trainerA, 5)))
                .isInstanceOf(AccountAccessException.class);
        }
        assertThat(memberships.capacity(trainerA)).isEqualTo(new Capacity(null, 0, 0));
    }

    @Test
    void capacityJoinsTheCallersTransaction() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            setCapacity(trainerA, 5);
            assertThat(memberships.capacity(trainerA).maxMembers()).isEqualTo(5);
            status.setRollbackOnly();
        });
        assertThat(memberships.capacity(trainerA).maxMembers()).isNull();
        assertThat(capacityHistory(trainerA)).isEmpty();
    }

    @Test
    void shrinkingSeesApprovalsCommittedAfterTheCallersSnapshot() throws Exception {
        setCapacity(trainerA, 2);
        active(trainerA, memberA);
        String second = pending(trainerA, memberB);

        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertRefused(() -> outer.executeWithoutResult(status -> {
            assertThat(memberships.capacity(trainerA).activeCount()).isEqualTo(1);
            assertThat(CompletableFuture.supplyAsync(() -> approveStatus(trainerA, second)).join()).isEqualTo(200);
            setCapacity(trainerA, 1);
        }), "TRAINER_CAPACITY_BELOW_ACTIVE");
        assertThat(memberships.capacity(trainerA)).isEqualTo(new Capacity(2, 2, 0));
    }

    // ---------------------------------------------------------------- 동시 요청

    @Test
    void onlyOneApprovalGetsTheLastSeat() throws Exception {
        setCapacity(trainerA, 1);
        List<Callable<MockHttpServletResponse>> approvals = new ArrayList<>();
        for (String member : List.of(memberA, memberB, user("MEMBER", null))) {
            String applicationId = pending(trainerA, member);
            approvals.add(() -> approve(trainerA, applicationId));
        }

        assertThat(race(approvals)).extracting(MockHttpServletResponse::getStatus)
            .containsExactlyInAnyOrder(200, 409, 409);
        assertThat(count("trainer_links", "trainer_id", trainerA)).isEqualTo(1);
        assertThat(memberships.capacity(trainerA)).isEqualTo(new Capacity(1, 1, 0));
    }

    @Test
    void approvingOneApplicationSeveralTimesAtOnceMakesOneLink() throws Exception {
        setCapacity(trainerA, 1);
        String applicationId = pending(trainerA, memberA);
        Callable<MockHttpServletResponse> approval = () -> approve(trainerA, applicationId);

        List<MockHttpServletResponse> responses = race(List.of(approval, approval, approval));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(200);
        assertThat(json(responses.get(1))).isEqualTo(json(responses.get(0)));
        assertThat(json(responses.get(2))).isEqualTo(json(responses.get(0)));
        assertThat(count("trainer_links", "trainer_id", trainerA)).isEqualTo(1);
    }

    @Test
    void onlyOneOfTwoTrainersApprovingTheSameMemberAtOnceSucceeds() throws Exception {
        setCapacity(trainerA, 1);
        setCapacity(trainerB, 1);
        String first = pending(trainerA, memberA);
        String second = pending(trainerB, memberA);

        List<Integer> statuses = race(List.<Callable<Integer>>of(
            () -> approveStatus(trainerA, first), () -> approveStatus(trainerB, second)));

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        boolean firstWon = statuses.getFirst() == 200;
        assertThat(memberships.approvedTrainerIds(memberA)).containsExactly(firstWon ? trainerA : trainerB);
        assertThat(count("trainer_links", "member_id", memberA)).isEqualTo(1);
        // 진 쪽의 신청은 대기 중으로 남고, 이미 다른 트레이너가 있다는 이유로만 거절된다.
        assertError(firstWon ? approve(trainerB, second) : approve(trainerA, first), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertThat(statusSeenBy(firstWon ? trainerB : trainerA, firstWon ? second : first)).isEqualTo("PENDING");
    }

    @Test
    void aCodeMakesOneApplicationHoweverItIsRaced() throws Exception {
        String shared = code(trainerA);
        assertThat(race(List.<Callable<Integer>>of(
            () -> apply(memberA, shared).getStatus(), () -> apply(memberB, shared).getStatus())))
            .containsExactlyInAnyOrder(200, 404);
        assertThat(count("trainer_memberships", "trainer_id", trainerA)).isEqualTo(1);

        String doubleClicked = code(trainerB);
        Callable<MockHttpServletResponse> click = () -> apply(memberA, doubleClicked);
        List<MockHttpServletResponse> responses = race(List.of(click, click, click));
        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(200);
        assertThat(json(responses.get(1))).isEqualTo(json(responses.get(0)));
        assertThat(count("trainer_memberships", "trainer_id", trainerB)).isEqualTo(1);
    }

    @Test
    void shrinkingAndApprovingAtOnceNeverExceedsTheCapacity() throws Exception {
        setCapacity(trainerA, 2);
        active(trainerA, memberA);
        String second = pending(trainerA, memberB);

        assertThat(race(List.<Callable<Integer>>of(() -> approveStatus(trainerA, second), () -> {
            try {
                setCapacity(trainerA, 1);
                return 200;
            } catch (MembershipException e) {
                return e.getStatus().value();
            }
        }))).containsExactlyInAnyOrder(200, 409);
        Capacity capacity = memberships.capacity(trainerA);
        assertThat(capacity.activeCount()).isLessThanOrEqualTo(capacity.maxMembers());
    }

    @Test
    void cancellingAndApprovingAtOnceHasOneWinner() throws Exception {
        setCapacity(trainerA, 1);
        String applicationId = pending(trainerA, memberA);

        List<Integer> statuses = race(List.<Callable<Integer>>of(
            () -> approveStatus(trainerA, applicationId), () -> cancel(memberA, applicationId).getStatus()));

        assertThat(statuses).isIn(List.of(200, 409), List.of(409, 204));
        assertThat(memberships.capacity(trainerA).activeCount()).isEqualTo(statuses.get(0) == 200 ? 1 : 0);
        assertThat(count("trainer_links", "trainer_id", trainerA)).isEqualTo(statuses.get(0) == 200 ? 1 : 0);
    }

    // ---------------------------------------------------------------- 권한

    @Test
    void outsidersCannotSeeOrDecideAnApplication() throws Exception {
        setCapacity(trainerA, 5);
        setCapacity(trainerB, 5);
        String applicationId = pending(trainerA, memberA);

        for (String action : List.of("approve", "reject")) {
            assertThat(decide(trainerB, applicationId, action).getStatus()).isEqualTo(404);
            assertThat(decide(trainerA, UUID.randomUUID().toString(), action).getStatus()).isEqualTo(404);
            for (String other : List.of(memberA, memberB, admin)) {
                assertThat(decide(other, applicationId, action).getStatus()).isEqualTo(403);
            }
        }
        assertThat(cancel(memberB, applicationId).getStatus()).isEqualTo(404);
        for (String other : List.of(trainerA, trainerB, admin)) {
            assertThat(cancel(other, applicationId).getStatus()).isEqualTo(403);
            assertThat(call(other, get(BASE + "/applications")).getStatus()).isEqualTo(403);
            assertThat(apply(other, code(trainerA)).getStatus()).isEqualTo(403);
        }
        for (String other : List.of(memberA, admin)) {
            assertThat(call(other, get(BASE)).getStatus()).isEqualTo(403);
            assertThat(call(other, get(BASE + "/capacity")).getStatus()).isEqualTo(403);
            assertThat(call(other, post(BASE + "/code")).getStatus()).isEqualTo(403);
            assertThat(call(other, delete(BASE + "/code")).getStatus()).isEqualTo(403);
        }
        assertThat(json(call(trainerB, get(BASE)))).isEmpty();
        assertThat(json(call(memberB, get(BASE + "/applications")))).isEmpty();
        assertThat(statusSeenBy(trainerA, applicationId)).isEqualTo("PENDING");
    }

    @Test
    void anApplicantWhoBecomesATrainerCannotApproveTheirOwnApplication() throws Exception {
        setCapacity(trainerA, 5);
        String applicationId = pending(trainerA, memberA);
        changeAccount(memberA, "TRAINER", "ACTIVE");
        setCapacity(memberA, 5);

        assertThat(approve(memberA, applicationId).getStatus()).isEqualTo(404);
        assertError(approve(trainerA, applicationId), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertThat(count("trainer_links", "trainer_id", trainerA)).isZero();
    }

    // ---------------------------------------------------------------- 무효화

    @Test
    void suspensionAndRestoreOfTheMemberNeverRevivesTheApproval() throws Exception {
        setCapacity(trainerA, 1);
        JsonNode first = active(trainerA, memberA);
        String oldLink = first.path("linkId").asText();
        String waiting = pending(trainerB, memberA);
        setCapacity(trainerB, 1);

        changeAccount(memberA, "MEMBER", "BANNED");
        assertEnded(oldLink, trainerA, memberA);
        assertError(approve(trainerB, waiting), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        changeAccount(memberA, "MEMBER", "ACTIVE");
        grantService(memberA);
        assertEnded(oldLink, trainerA, memberA);
        assertThat(statusSeenBy(trainerA, first.path("applicationId").asText())).isEqualTo("RELEASED");
        assertThat(statusSeenBy(trainerB, waiting)).isEqualTo("CANCELED");
        assertError(approve(trainerB, waiting), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertError(approve(trainerA, first.path("applicationId").asText()), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");

        String newLink = active(trainerA, memberA).path("linkId").asText();
        assertThat(newLink).isNotEqualTo(oldLink);
        assertThat(memberships.approved(newLink)).isTrue();
        assertThat(memberships.approved(oldLink)).isFalse();
    }

    @Test
    void demotionAndRepromotionOfTheTrainerKillsLinksApplicationsAndTheCode() throws Exception {
        setCapacity(trainerA, 3);
        String linkId = active(trainerA, memberA).path("linkId").asText();
        String waiting = pending(trainerA, memberB);
        String code = code(trainerA);

        changeAccount(trainerA, "MEMBER", "ACTIVE");
        assertEnded(linkId, trainerA, memberA);
        assertThat(call(trainerA, get(BASE)).getStatus()).isEqualTo(403);
        assertThat(apply(memberB, code).getStatus()).isEqualTo(404);

        changeAccount(trainerA, "TRAINER", "ACTIVE");
        assertEnded(linkId, trainerA, memberA);
        assertThat(statusSeenBy(trainerA, waiting)).isEqualTo("CANCELED");
        assertThat(apply(memberB, code).getStatus()).isEqualTo(404);
        assertThat(pending(trainerA, memberB)).isNotEqualTo(waiting);
    }

    @Test
    void disconnectingFreesTheSeatAndNeedsANewApplication() throws Exception {
        setCapacity(trainerA, 1);
        JsonNode first = active(trainerA, memberA);
        String linkId = first.path("linkId").asText();
        String waiting = pending(trainerA, memberB);
        assertError(approve(trainerA, waiting), 409, "TRAINER_CAPACITY_FULL");

        assertThat(call(memberA, delete("/api/trainer/links/{id}", linkId)).getStatus()).isEqualTo(204);

        assertEnded(linkId, trainerA, memberA);
        JsonNode released = json(call(memberA, get(BASE + "/applications"))).get(0);
        assertThat(released.path("status").asText()).isEqualTo("RELEASED");
        assertThat(released.path("linkId").isNull()).isTrue();
        assertError(approve(trainerA, first.path("applicationId").asText()), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertThat(approve(trainerA, waiting).getStatus()).isEqualTo(200);
    }

    /** 이 테스트의 설정에는 PT 가 없으므로 예약을 취소하는 빈도 없다. */
    @Test
    void pausingResumingAndEndingWorkWhilePtIsOff() throws Exception {
        setCapacity(trainerA, 1);
        String linkId = active(trainerA, memberA).path("linkId").asText();
        String path = "/api/trainer/relationships/{id}/";
        assertThat(call(memberA, post(path + "pause", linkId)).getStatus()).isEqualTo(200);
        assertThat(memberships.approvedTrainerIds(memberA)).isEmpty();
        assertThat(call(memberA, post(path + "resume", linkId).contentType(MediaType.APPLICATION_JSON)
            .content("{\"confirmed\":true,\"noticeVersion\":\"%s\"}".formatted(
                com.fitcore.api.domain.trainer.privacy.ConsentPurpose.SERVICE.version()))).getStatus()).isEqualTo(200);
        assertThat(memberships.approvedTrainerIds(memberA)).containsExactly(trainerA);
        assertThat(call(memberA, post(path + "end", linkId)).getStatus()).isEqualTo(200);
        assertEnded(linkId, trainerA, memberA);
    }

    @Test
    void aLinkMadeWithoutApprovalIsNeverApprovedAndIsReplacedNotAdopted() throws Exception {
        setCapacity(trainerA, 5);
        String legacy = linkRepository.saveAndFlush(TrainerLinkEntity.builder()
            .trainerId(trainerA).memberId(memberA).trainerEpoch(1).memberEpoch(1)
            .createdAt(LocalDateTime.of(2026, 12, 28, 0, 0)).build()).getId();

        assertEnded(legacy, trainerA, memberA);
        assertThat(json(call(trainerA, get(BASE)))).isEmpty();

        String approved = active(trainerA, memberA).path("linkId").asText();
        assertThat(approved).isNotEqualTo(legacy);
        assertThat(memberships.approved(legacy)).isFalse();
        assertThat(linkRepository.findById(legacy).orElseThrow().getRevokedAt()).isNotNull();
    }

    @Test
    void purgeOfEitherSideRunsUnchangedAndKeepsTheAuditWithoutIds() throws Exception {
        setCapacity(trainerA, 5);
        active(trainerA, memberA);
        active(trainerA, memberB);
        code(trainerA);
        Long auditId = jdbc.queryForObject(
            "SELECT MAX(audit_id) FROM trainer_capacity_audit WHERE trainer_id = ?", Long.class, trainerA);

        purge(memberB);
        assertThat(count("trainer_memberships", "member_id", memberB)).isZero();
        assertThat(memberships.capacity(trainerA)).isEqualTo(new Capacity(5, 1, 4));

        purge(trainerA);
        assertThat(count("trainer_memberships", "member_id", memberA)).isZero();
        assertThat(count("trainer_member_codes", "trainer_id", trainerA)).isZero();
        assertThat(count("trainer_member_capacities", "trainer_id", trainerA)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_capacity_audit WHERE audit_id = ?"
            + " AND trainer_id IS NULL AND actor_id = ?", Integer.class, auditId, admin)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 코드와 신청 상태

    @Test
    void replacedRevokedExpiredAndUsedCodesAllLookUnknown() throws Exception {
        MockHttpServletResponse unknown = apply(memberA, "0000000000000000");
        assertThat(unknown.getStatus()).isEqualTo(404);
        String unknownCode = json(unknown).path("code").asText();

        String replaced = code(trainerA);
        String revoked = code(trainerA);
        assertError(apply(memberA, replaced), 404, unknownCode);
        for (int i = 0; i < 2; i++) {
            assertThat(call(trainerA, delete(BASE + "/code")).getStatus()).isEqualTo(204);
        }
        assertError(apply(memberA, revoked), 404, unknownCode);

        String expired = code(trainerA);
        jdbc.update("UPDATE trainer_member_codes SET expires_at = ? WHERE trainer_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), trainerA);
        assertError(apply(memberA, expired), 404, unknownCode);

        String used = code(trainerA);
        JsonNode application = json(apply(memberB, " " + used.toLowerCase().replaceAll("(.{4})", "$1-")));
        assertThat(application.path("status").asText()).isEqualTo("PENDING");
        assertError(apply(memberA, used), 404, unknownCode);
        assertThat(json(apply(memberB, used))).isEqualTo(application);
        assertThat(count("trainer_memberships", "trainer_id", trainerA)).isEqualTo(1);
    }

    @Test
    void anOpenApplicationIsReusedAndLeavesTheNewCodeUnspent() throws Exception {
        String applicationId = pending(trainerA, memberA);
        String next = code(trainerA);

        assertThat(json(apply(memberA, next)).path("applicationId").asText()).isEqualTo(applicationId);
        assertThat(apply(memberB, next).getStatus()).isEqualTo(200);
    }

    @Test
    void endedApplicationsStayEndedAndAnOldCodeDoesNotReopenThem() throws Exception {
        setCapacity(trainerA, 5);
        String code = code(trainerA);
        String canceled = json(apply(memberA, code)).path("applicationId").asText();
        for (int i = 0; i < 2; i++) {
            assertThat(cancel(memberA, canceled).getStatus()).isEqualTo(204);
        }
        assertThat(apply(memberA, code).getStatus()).isEqualTo(404);
        assertError(approve(trainerA, canceled), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertError(decide(trainerA, canceled, "reject"), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");

        String rejected = pending(trainerA, memberA);
        for (int i = 0; i < 2; i++) {
            assertThat(json(decide(trainerA, rejected, "reject")).path("status").asText()).isEqualTo("REJECTED");
        }
        assertError(approve(trainerA, rejected), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertError(cancel(memberA, rejected), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");

        String active = active(trainerA, memberA).path("applicationId").asText();
        assertError(cancel(memberA, active), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertError(decide(trainerA, active, "reject"), 409, "TRAINER_MEMBERSHIP_INVALID_STATE");
        assertThat(json(call(memberA, get(BASE + "/applications"))).findValuesAsText("status"))
            .containsExactlyInAnyOrder("CANCELED", "REJECTED", "ACTIVE");
    }

    @Test
    void malformedCodesAreBadRequestsAndGuessingIsLimitedPerMember() throws Exception {
        for (String body : List.of("{", "{}", "{\"code\":\" \"}", "{\"code\":\"" + "A".repeat(65) + "\"}")) {
            assertThat(call(memberA, post(BASE + "/applications")
                .contentType(MediaType.APPLICATION_JSON).content(body)).getStatus()).as(body).isEqualTo(400);
        }
        for (int i = 0; i < 10; i++) {
            assertThat(apply(memberB, "000000000000000" + i).getStatus()).isEqualTo(404);
        }
        MockHttpServletResponse limited = apply(memberB, code(trainerA));
        assertError(limited, 429, "TRAINER_RATE_LIMIT");
        assertThat(Integer.parseInt(limited.getHeader("Retry-After"))).isBetween(1, 60);
        assertThat(limited.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(apply(memberA, "0000000000000000").getStatus()).isEqualTo(404);
    }

    // ---------------------------------------------------------------- helpers

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").name("SECRET name").nickname(nickname).build()).getUserId();
        changeAccount(userId, role, "ACTIVE");
        if ("MEMBER".equals(role)) grantService(userId);
        return userId;
    }

    private void grantService(String userId) {
        var service = com.fitcore.api.domain.trainer.privacy.ConsentPurpose.SERVICE;
        privacy.grant(userId, service, service.version());
    }

    private void changeAccount(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private void setCapacity(String trainerId, int maxMembers) {
        signedIn(admin, adminIdentity, () -> memberships.setCapacity(admin, trainerId, maxMembers));
    }

    private void signedIn(String userId, String socialAccountId, Runnable action) {
        PrincipalDetails principal = new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), socialAccountId);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String code(String trainerId) throws Exception {
        MockHttpServletResponse response = call(trainerId, post(BASE + "/code"));
        assertThat(response.getStatus()).isEqualTo(200);
        return json(response).path("code").asText();
    }

    private String pending(String trainerId, String memberId) throws Exception {
        JsonNode application = json(apply(memberId, code(trainerId)));
        assertThat(application.path("status").asText()).isEqualTo("PENDING");
        return application.path("applicationId").asText();
    }

    private JsonNode active(String trainerId, String memberId) throws Exception {
        MockHttpServletResponse response = approve(trainerId, pending(trainerId, memberId));
        assertThat(response.getStatus()).isEqualTo(200);
        return json(response);
    }

    private MockHttpServletResponse apply(String userId, String code) throws Exception {
        return call(userId, post(BASE + "/applications").contentType(MediaType.APPLICATION_JSON)
            .content("{\"code\":\"%s\"}".formatted(code)));
    }

    private MockHttpServletResponse cancel(String userId, String applicationId) throws Exception {
        return call(userId, delete(BASE + "/applications/{id}", applicationId));
    }

    private MockHttpServletResponse approve(String userId, String applicationId) throws Exception {
        return decide(userId, applicationId, "approve");
    }

    private int approveStatus(String userId, String applicationId) {
        try {
            return approve(userId, applicationId).getStatus();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private MockHttpServletResponse decide(String userId, String applicationId, String action) throws Exception {
        return call(userId, post(BASE + "/{id}/" + action, applicationId));
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse();
    }

    private String statusSeenBy(String trainerId, String applicationId) throws Exception {
        for (JsonNode listed : json(call(trainerId, get(BASE)))) {
            if (listed.path("applicationId").asText().equals(applicationId)) return listed.path("status").asText();
        }
        throw new AssertionError("application is not listed");
    }

    private void assertEnded(String linkId, String trainerId, String memberId) {
        assertThat(memberships.approved(linkId)).isFalse();
        assertThat(memberships.approvedTrainerIds(memberId)).doesNotContain(trainerId);
        assertThat(memberships.capacity(trainerId).activeCount()).isZero();
        assertDenied(trainerId, memberId);
    }

    private void assertDenied(String trainerId, String memberId) {
        assertThatThrownBy(() -> memberships.requireApprovedLink(trainerId, memberId))
            .isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.ACCESS_DENIED));
    }

    private void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(json(response).path("code").asText()).isEqualTo(code);
    }

    private static void assertRefused(ThrowingCallable action, String code) {
        assertThatThrownBy(action).isInstanceOfSatisfying(MembershipException.class,
            e -> assertThat(e.getCode()).isEqualTo(code));
    }

    private static <T> List<T> race(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier start = new CyclicBarrier(tasks.size());
        List<Future<T>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) results.add(future.get());
        return results;
    }

    private List<String> capacityHistory(String trainerId) {
        return jdbc.query("SELECT old_max, new_max FROM trainer_capacity_audit WHERE trainer_id = ? AND actor_id = ?"
            + " ORDER BY audit_id", (rs, row) -> rs.getString("old_max") + ">" + rs.getString("new_max"), trainerId, admin);
    }

    private void purge(String userId) {
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), userId);
        assertThat(purger.purgeUser(userId, LocalDateTime.of(2100, 1, 1, 0, 0))).containsEntry("user_profiles", 1);
    }

    private int count(String table, String column, String value) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
