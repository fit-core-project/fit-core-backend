package com.fitcore.api.domain.trainer.coaching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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
import com.fitcore.api.domain.trainer.account.MasterBootstrapService;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.SocialAccountRepository;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;

/**
 * 가짜 객체 없이 실제 보안 필터, 관리자의 트레이너 지정, 초대 수락, H2 스키마를 거쳐 일정 기능을 확인한다.
 * 트레이너 둘과 회원 둘이며 모두 합성 자료다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + LinkAcceptedCopiesIntegrationTest.MASTER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LinkAcceptedCopiesIntegrationTest {
    static final String MASTER_SUBJECT = "synthetic-master-accepted-copies-test";
    private static final String REASON = "{\"reasonCode\":\"OTHER\"}";
    private static final String SOURCE_TITLE = "SECRET 트레이너 원본 제목";
    private static final String COPY_TITLE = "가져온 루틴";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private AcceptedCopies acceptedCopies;
    @Autowired
    private TrainerLinks links;
    @Autowired
    private TrainerMemberships memberships;
    @Autowired
    private com.fitcore.api.domain.trainer.privacy.PrivacyConsentService privacy;
    @Autowired
    private TrainerAccess access;
    @Autowired
    private MasterBootstrapService masterBootstrap;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private RoutineDraftRepository drafts;
    @Autowired
    private RoutineFinalRepository finals;
    @Autowired
    private WithdrawnUserDataPurger purger;

    private final ObjectMapper json = new ObjectMapper();
    private Login master;
    private Login trainerA;
    private Login trainerB;
    private Login memberA;
    private Login memberB;
    private String sourceA;
    private String sourceB;

    private record Login(String userId, String socialAccountId) {
    }

    private record Connection(String linkId, String copyId, String inviteId) {
    }

    private enum AccessChange { TRAINER_REVOKED, TRAINER_SUSPENDED, TRAINER_RESTORED, MEMBER_SUSPENDED, MEMBER_RESTORED }

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
        master = login("kakao", MASTER_SUBJECT);
        masterBootstrap.onVerifiedLogin(socialAccounts.findById(master.socialAccountId()).orElseThrow());
        trainerA = approvedTrainer();
        trainerB = approvedTrainer();
        memberA = member();
        memberB = member();
        sourceA = routine(trainerA);
        sourceB = routine(trainerB);
    }

    // ------------------------------------------------------------ 정상 흐름과 노출 범위

    @Test
    void acceptedCopyCompletesTheScheduleFlowWithoutRawData() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        assertThat(acceptedCopies).isInstanceOf(LinkAcceptedCopies.class);
        assertThat(acceptedCopies.forLink(own.linkId()))
            .containsExactly(new AcceptedCopies.Copy(own.copyId(), sourceA));

        String requestId = uuid();
        String scheduleId = body(propose(trainerA, own.linkId(), own.copyId(), requestId), 201).path("scheduleId").asText();
        assertThat(body(propose(trainerA, own.linkId(), own.copyId(), requestId), 201).path("scheduleId").asText())
            .isEqualTo(scheduleId);
        assertThat(decide(trainerA, own.linkId(), scheduleId, "ACCEPT").getStatus()).isEqualTo(403);
        assertThat(body(decide(memberA, own.linkId(), scheduleId, "ACCEPT"), 200).path("status").asText())
            .isEqualTo("ACCEPTED");

        String codeHash = jdbc.queryForObject("SELECT code_hash FROM trainer_invites WHERE invite_id = ?",
            String.class, own.inviteId());
        for (Login party : List.of(trainerA, memberA)) {
            MockHttpServletResponse response = board(party, own.linkId());
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
            JsonNode board = body(response, 200);
            assertThat(board.path("available").asBoolean()).isTrue();
            assertThat(board.path("copies")).hasSize(1);
            assertThat(board.path("copies").get(0)).hasSize(2);
            assertThat(board.at("/copies/0/copyId").asText()).isEqualTo(own.copyId());
            assertThat(board.at("/copies/0/title").asText()).isEqualTo(party == trainerA ? SOURCE_TITLE : COPY_TITLE);
            assertThat(board.path("schedules")).hasSize(1);
            assertThat(board.at("/schedules/0/status").asText()).isEqualTo("ACCEPTED");
            assertThat(board.at("/schedules/0/adherence").isObject()).isEqualTo(party == memberA);
            assertThat(text(response)).doesNotContain(sourceA, own.inviteId(), codeHash, trainerA.userId(),
                memberA.userId(), party == trainerA ? COPY_TITLE : SOURCE_TITLE);
        }
        // 복제본 식별자를 알아도 트레이너가 회원의 루틴 원문을 열 수는 없다.
        assertThat(call(trainerA, get("/api/routines/finals/{id}", own.copyId())).getStatus()).isEqualTo(403);
    }

    @Test
    void everyLinkSeesOnlyItsOwnCopies() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        Connection sameMember = connect(memberA, trainerB, sourceB);
        Connection sameTrainer = connect(memberB, trainerA, sourceA);
        String privateRoutine = routine(memberA);

        assertThat(copyIds(own.linkId())).containsExactly(own.copyId());
        assertThat(copyIds(sameMember.linkId())).containsExactly(sameMember.copyId());
        assertThat(copyIds(sameTrainer.linkId())).containsExactly(sameTrainer.copyId());

        for (String notThisLink : List.of(sameMember.copyId(), sameTrainer.copyId(), privateRoutine, sourceA, uuid())) {
            assertThat(propose(trainerA, own.linkId(), notThisLink, uuid()).getStatus()).isEqualTo(404);
        }
        for (Login outsider : List.of(trainerB, memberB, master)) {
            assertThat(board(outsider, own.linkId()).getStatus()).isEqualTo(404);
            assertThat(propose(outsider, own.linkId(), own.copyId(), uuid()).getStatus()).isEqualTo(404);
        }
        assertThat(propose(memberA, own.linkId(), own.copyId(), uuid()).getStatus()).isEqualTo(403);
        assertThat(mockMvc.perform(get(schedules(own.linkId()))).andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(count("trainer_coaching_schedules", "link_id", own.linkId())).isZero();

        assertThat(acceptedCopies.forLink(null)).isEmpty();
        assertThat(acceptedCopies.forLink(uuid())).isEmpty();
    }

    @Test
    void invitesThatWereNotAcceptedAddNothing() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        JsonNode open = invite(trainerA, sourceA);
        assertThat(call(memberA, post("/api/trainer/invites/preview"),
            "{\"code\":\"%s\"}".formatted(open.path("code").asText())).getStatus()).isEqualTo(200);
        JsonNode revoked = invite(trainerA, sourceA);
        assertThat(revokeInvite(revoked.path("inviteId").asText())).isEqualTo(204);
        assertThat(accept(memberA, revoked).getStatus()).isEqualTo(404);

        assertThat(copyIds(own.linkId())).containsExactly(own.copyId());
    }

    // ------------------------------------------------------------ 중복

    @Test
    void retriesAndRepeatedRevocationsNeitherDuplicateNorRevive() throws Exception {
        approveMember(memberA, trainerA);
        JsonNode invite = invite(trainerA, sourceA);
        Connection first = accepted(memberA, invite);
        assertThat(accepted(memberA, invite)).isEqualTo(first);
        assertThat(copyIds(first.linkId())).containsExactly(first.copyId());

        // 이미 쓴 초대의 회수는 연결 해제가 아니다. 여러 번 눌러도 받은 복제본은 그대로다.
        assertThat(revokeInvite(first.inviteId())).isEqualTo(204);
        assertThat(revokeInvite(first.inviteId())).isEqualTo(204);
        assertThat(copyIds(first.linkId())).containsExactly(first.copyId());

        String requestId = uuid();
        String scheduleId = body(propose(trainerA, first.linkId(), first.copyId(), requestId), 201)
            .path("scheduleId").asText();
        assertThat(disconnect(memberA, first.linkId())).isEqualTo(204);
        assertThat(disconnect(memberA, first.linkId())).isEqualTo(204);
        assertThat(disconnect(trainerA, first.linkId())).isEqualTo(204);

        assertClosed(first.linkId());
        assertThat(propose(trainerA, first.linkId(), first.copyId(), requestId).getStatus()).isEqualTo(404);
        assertThat(decide(memberA, first.linkId(), scheduleId, "ACCEPT").getStatus()).isEqualTo(404);
        assertThat(accept(memberA, invite).getStatus()).isEqualTo(404);

        // 다시 연결해도 새로 수락한 복제본만 쓸 수 있고 이전 연결은 되살아나지 않는다.
        Connection again = connect(memberA, trainerA, sourceA);
        assertThat(again.linkId()).isNotEqualTo(first.linkId());
        assertThat(copyIds(again.linkId())).containsExactly(again.copyId());
        assertThat(propose(trainerA, again.linkId(), first.copyId(), uuid()).getStatus()).isEqualTo(404);
        assertThat(body(board(memberA, again.linkId()), 200).path("schedules")).isEmpty();
        assertClosed(first.linkId());
    }

    @Test
    void twoAcceptedInvitesShareTheLinkInAcceptanceOrder() throws Exception {
        Connection first = connect(memberA, trainerA, sourceA);
        Connection second = connect(memberA, trainerA, sourceA);
        assertThat(second.linkId()).isEqualTo(first.linkId());

        for (List<Connection> order : List.of(List.of(first, second), List.of(second, first))) {
            for (int i = 0; i < order.size(); i++) {
                setInvite(order.get(i).inviteId(), "used_at", LocalDateTime.of(2026, 12, 28, 10, i));
            }
            assertThat(copyIds(first.linkId())).containsExactly(order.get(0).copyId(), order.get(1).copyId());
        }
        assertThat(propose(trainerA, first.linkId(), first.copyId(), uuid()).getStatus()).isEqualTo(201);
        assertThat(propose(trainerA, first.linkId(), second.copyId(), uuid()).getStatus()).isEqualTo(201);
    }

    // ------------------------------------------------------------ 역할, epoch, 해제

    @ParameterizedTest
    @EnumSource(AccessChange.class)
    void anyRoleOrEpochChangeClosesTheScheduleForGood(AccessChange change) throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        String requestId = uuid();
        assertThat(propose(trainerA, own.linkId(), own.copyId(), requestId).getStatus()).isEqualTo(201);

        Login target = change.name().startsWith("TRAINER") ? trainerA : memberA;
        String account = "/api/admin/accounts/" + target.userId();
        if (change == AccessChange.TRAINER_REVOKED) {
            admin("/api/admin/trainers/" + target.userId() + "/revoke", REASON);
        } else {
            admin(account + "/suspend", REASON);
        }
        if (change.name().endsWith("RESTORED")) {
            admin(account + "/restore", "{\"reasonCode\":\"OTHER\",\"restoreTrainer\":true}");
            // 양쪽 역할이 정상으로 돌아와도 이미 끝난 연결은 열리지 않는다.
            assertThat(access.activeTrainer(trainerA.userId())).isTrue();
            assertThat(access.activeMember(memberA.userId())).isTrue();
        }

        // 회원이 받은 루틴은 유지한다. 어느 한쪽이라도 권한을 잃으면 연결에 속한 일정은 지운다.
        assertThat(count("trainer_invites", "copied_final_id", own.copyId())).isEqualTo(1);
        assertThat(count("trainer_coaching_schedules", "link_id", own.linkId())).isZero();
        assertThat(links.active(own.linkId())).isFalse();
        assertThat(acceptedCopies.forLink(own.linkId())).isEmpty();
        for (Login party : List.of(trainerA, memberA)) {
            boolean canSignIn = access.activeTrainer(party.userId()) || access.activeMember(party.userId());
            int expected = canSignIn ? 404 : 401;
            assertThat(board(party, own.linkId()).getStatus()).isEqualTo(expected);
            assertThat(propose(party, own.linkId(), own.copyId(), requestId).getStatus()).isEqualTo(expected);
        }
    }

    @Test
    void aDisconnectCommittedInTheMiddleOfARequestIsSeen() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        TransactionTemplate request = new TransactionTemplate(transactionManager);
        request.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        List<AcceptedCopies.Copy> afterDisconnect = request.execute(status -> {
            // 여기서 연결 엔티티가 영속성 컨텍스트에 남는다.
            assertThat(acceptedCopies.forLink(own.linkId())).hasSize(1);
            CompletableFuture.runAsync(() -> jdbc.update(
                "UPDATE trainer_links SET revoked_at = ?, active_marker = NULL WHERE link_id = ?",
                LocalDateTime.of(2026, 12, 28, 0, 0), own.linkId())).join();
            return acceptedCopies.forLink(own.linkId());
        });

        assertThat(afterDisconnect).isEmpty();
        assertClosed(own.linkId());
    }

    // ------------------------------------------------------------ 소유자, 원본, 삭제

    @Test
    void anInviteRowThatDoesNotMatchTheLinkIsIgnored() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        Connection other = connect(memberA, trainerB, sourceB);
        Map<String, Object> mismatches = new LinkedHashMap<>();
        mismatches.put("used_at", null);
        mismatches.put("revoked_at", LocalDateTime.of(2026, 12, 28, 0, 0));
        mismatches.put("member_id", memberB.userId());
        mismatches.put("trainer_id", trainerB.userId());
        mismatches.put("trainer_epoch", access.epoch(trainerA.userId()) + 1);
        mismatches.put("link_id", other.linkId());
        mismatches.put("copied_final_id", routine(memberB));
        mismatches.put("routine_final_id", sourceB);

        for (Map.Entry<String, Object> mismatch : mismatches.entrySet()) {
            String column = mismatch.getKey();
            Object original = jdbc.queryForMap("SELECT " + column + " FROM trainer_invites WHERE invite_id = ?",
                own.inviteId()).get(column);
            setInvite(own.inviteId(), column, mismatch.getValue());
            assertThat(acceptedCopies.forLink(own.linkId())).as(column).isEmpty();
            assertThat(copyIds(other.linkId())).as(column).containsExactly(other.copyId());
            assertThat(propose(trainerA, own.linkId(), own.copyId(), uuid()).getStatus()).as(column).isEqualTo(404);
            setInvite(own.inviteId(), column, original);
            assertThat(copyIds(own.linkId())).as(column).containsExactly(own.copyId());
        }
    }

    @Test
    void theCopyAndTheSourceMustStillBelongToTheirOwners() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        for (Map.Entry<String, String> routine : Map.of(own.copyId(), memberA.userId(), sourceA, trainerA.userId())
            .entrySet()) {
            setOwner(routine.getKey(), memberB.userId());
            assertThat(acceptedCopies.forLink(own.linkId())).isEmpty();
            assertThat(propose(trainerA, own.linkId(), own.copyId(), uuid()).getStatus()).isEqualTo(404);
            setOwner(routine.getKey(), routine.getValue());
            assertThat(copyIds(own.linkId())).containsExactly(own.copyId());
        }
    }

    @Test
    void deletingTheCopyRemovesItsSchedulesButKeepsTheLink() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        Connection kept = connect(memberA, trainerA, sourceA);
        assertThat(propose(trainerA, own.linkId(), own.copyId(), uuid()).getStatus()).isEqualTo(201);

        jdbc.update("DELETE FROM routine_finals WHERE routine_final_id = ?", own.copyId());

        assertThat(links.active(own.linkId())).isTrue();
        assertThat(copyIds(own.linkId())).containsExactly(kept.copyId());
        assertThat(body(board(trainerA, own.linkId()), 200).path("schedules")).isEmpty();
        assertThat(propose(trainerA, own.linkId(), own.copyId(), uuid()).getStatus()).isEqualTo(404);
    }

    @Test
    void deletingTheSourceClosesTheScheduleButLeavesTheMembersCopy() throws Exception {
        Connection own = connect(memberA, trainerA, sourceA);
        String scheduleId = body(propose(trainerA, own.linkId(), own.copyId(), uuid()), 201).path("scheduleId").asText();

        jdbc.update("DELETE FROM routine_finals WHERE routine_final_id = ?", sourceA);

        assertThat(links.active(own.linkId())).isTrue();
        assertThat(acceptedCopies.forLink(own.linkId())).isEmpty();
        for (Login party : List.of(trainerA, memberA)) {
            JsonNode board = body(board(party, own.linkId()), 200);
            assertThat(board.path("copies")).isEmpty();
            assertThat(board.path("schedules")).isEmpty();
        }
        assertThat(decide(memberA, own.linkId(), scheduleId, "ACCEPT").getStatus()).isEqualTo(404);
        assertThat(call(memberA, get("/api/routines/finals/{id}", own.copyId())).getStatus()).isEqualTo(200);
    }

    @Test
    void withdrawalClosesTheScheduleBeforeAndAfterThePurge() throws Exception {
        Connection leaving = connect(memberA, trainerA, sourceA);
        Connection staying = connect(memberB, trainerA, sourceA);
        for (Connection connection : List.of(leaving, staying)) {
            assertThat(propose(trainerA, connection.linkId(), connection.copyId(), uuid()).getStatus()).isEqualTo(201);
        }

        withdraw(memberA);
        assertThat(acceptedCopies.forLink(leaving.linkId())).isEmpty();
        assertThat(board(trainerA, leaving.linkId()).getStatus()).isEqualTo(404);
        purge(memberA);
        assertThat(acceptedCopies.forLink(leaving.linkId())).isEmpty();
        assertThat(count("trainer_coaching_schedules", "link_id", leaving.linkId())).isZero();
        assertThat(copyIds(staying.linkId())).containsExactly(staying.copyId());

        withdraw(trainerA);
        assertThat(acceptedCopies.forLink(staying.linkId())).isEmpty();
        assertThat(board(memberB, staying.linkId()).getStatus()).isEqualTo(404);
        purge(trainerA);
        assertThat(acceptedCopies.forLink(staying.linkId())).isEmpty();
        assertThat(count("trainer_coaching_schedules", "link_id", staying.linkId())).isZero();
        assertThat(call(memberB, get("/api/routines/finals/{id}", staying.copyId())).getStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------ 연결과 계정

    /** 새 규칙으로는 둘째 트레이너를 승인할 수 없으므로, 둘째부터는 예전에 만들어진 연결로 둔다. */
    private void approveMember(Login member, Login trainer) throws Exception {
        var service = com.fitcore.api.domain.trainer.privacy.ConsentPurpose.SERVICE;
        privacy.grant(member.userId(), service, service.version());
        if (memberships.approvedTrainerIds(member.userId()).stream().anyMatch(id -> !id.equals(trainer.userId()))) {
            ApprovedLinkFixture.earlierTrainer(jdbc, trainer.userId(), member.userId());
            return;
        }
        var code = body(call(trainer, post("/api/trainer/members/code")), 200).required("code");
        var application = body(call(member, post("/api/trainer/members/applications"),
            "{\"code\":" + code + "}"), 200);
        body(call(trainer, post("/api/trainer/members/{id}/approve",
            application.required("applicationId").asText())), 200);
    }

    private Connection connect(Login member, Login trainer, String sourceId) throws Exception {
        approveMember(member, trainer);
        Connection connection = accepted(member, invite(trainer, sourceId));
        assertThat(links.active(connection.linkId()))
            .as("승인된 연결에서만 초대를 수락할 수 있다").isTrue();
        return connection;
    }

    private JsonNode invite(Login trainer, String sourceId) throws Exception {
        return body(call(trainer, post("/api/trainer/invites"), "{\"routineFinalId\":\"%s\"}".formatted(sourceId)), 200);
    }

    private MockHttpServletResponse accept(Login member, JsonNode invite) throws Exception {
        return call(member, post("/api/trainer/invites/accept"), "{\"code\":\"%s\",\"inviteId\":\"%s\",\"confirmed\":true}"
            .formatted(invite.path("code").asText(), invite.path("inviteId").asText()));
    }

    private Connection accepted(Login member, JsonNode invite) throws Exception {
        JsonNode accepted = body(accept(member, invite), 200);
        return new Connection(accepted.path("linkId").asText(), accepted.at("/routine/routineFinalId").asText(),
            invite.path("inviteId").asText());
    }

    private int revokeInvite(String inviteId) throws Exception {
        return call(trainerA, delete("/api/trainer/invites/{id}", inviteId)).getStatus();
    }

    private int disconnect(Login party, String linkId) throws Exception {
        return call(party, delete("/api/trainer/links/{id}", linkId)).getStatus();
    }

    private Login member() {
        return login("kakao", "k-" + uuid());
    }

    /** 소유자 관리자가 실제 API 로 지정한다. 역할 컬럼을 직접 바꾸면 정원과 이력이 없는 트레이너가 된다. */
    private Login approvedTrainer() throws Exception {
        Login trainer = member();
        assertThat(call(master, post("/api/admin/accounts/{id}/role", trainer.userId()), "{\"role\":\"TRAINER\"}")
            .getStatus()).isEqualTo(204);
        assertThat(access.activeTrainer(trainer.userId())).isTrue();
        return trainer;
    }

    private Login login(String provider, String subject) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(uuid() + "@fitcore.test").status(UserStatus.ACTIVE).build()).getUserId();
        String socialAccountId = uuid();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, ?, ?)",
            socialAccountId, userId, provider, subject);
        return new Login(userId, socialAccountId);
    }

    private void admin(String path, String body) throws Exception {
        assertThat(body(call(master, post(path), body), 200).path("changed").asBoolean()).isTrue();
    }

    private void withdraw(Login login) {
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), login.userId());
    }

    private void purge(Login login) {
        assertThat(purger.purgeUser(login.userId(), LocalDateTime.of(2100, 1, 1, 0, 0))).containsEntry("user_profiles", 1);
    }

    // ------------------------------------------------------------ 일정과 자료

    private void assertClosed(String linkId) throws Exception {
        assertThat(acceptedCopies.forLink(linkId)).isEmpty();
        assertThat(board(trainerA, linkId).getStatus()).isEqualTo(404);
        assertThat(board(memberA, linkId).getStatus()).isEqualTo(404);
    }

    private List<String> copyIds(String linkId) {
        return acceptedCopies.forLink(linkId).stream().map(AcceptedCopies.Copy::routineFinalId).toList();
    }

    private static String schedules(String linkId) {
        return "/api/trainer/coaching/links/" + linkId + "/schedules";
    }

    private MockHttpServletResponse board(Login login, String linkId) throws Exception {
        return call(login, get(schedules(linkId)));
    }

    private MockHttpServletResponse propose(Login login, String linkId, String copyId, String requestId) throws Exception {
        return call(login, post(schedules(linkId)), "{\"requestId\":\"%s\",\"copyId\":\"%s\",\"plannedDates\":[\"%s\"]}"
            .formatted(requestId, copyId, CoachingTime.today().plusDays(7)));
    }

    private MockHttpServletResponse decide(Login login, String linkId, String scheduleId, String action) throws Exception {
        return call(login, post(schedules(linkId) + "/" + scheduleId + "/decision"),
            "{\"action\":\"%s\",\"confirmed\":true}".formatted(action));
    }

    private String routine(Login owner) {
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
        payload.setSummaryTitle(SOURCE_TITLE);
        payload.setTotalEstimatedTime(45);
        payload.setRationaleSummary(List.of());
        payload.setWarnings(List.of());
        payload.setRoutineBlocks(List.of(block));

        RoutineDraftEntity draft = drafts.saveAndFlush(RoutineDraftEntity.builder()
            .userId(owner.userId()).sourceProfileVersion(1).targetSplitLabel("push")
            .generationStatus(GenerationStatus.success).statusReasonCode(StatusReasonCode.none).isFallback(false)
            .requestPayloadSnapshot(new RoutineGenerateRequest()).responsePayloadSnapshot(new AiRoutineResponse())
            .rationaleSummary(List.of()).build());
        return finals.saveAndFlush(RoutineFinalEntity.builder()
            .routineDraft(draft).userId(owner.userId()).targetSplitLabel("push").finalRoutinePayload(payload)
            .acceptedWithoutEdits(true).userEditSummary(List.of()).savedAt(LocalDateTime.now()).build()).getId();
    }

    private void setInvite(String inviteId, String column, Object value) {
        assertThat(jdbc.update("UPDATE trainer_invites SET " + column + " = ? WHERE invite_id = ?", value, inviteId))
            .isEqualTo(1);
    }

    private void setOwner(String routineFinalId, String userId) {
        assertThat(jdbc.update("UPDATE routine_finals SET user_id = ? WHERE routine_final_id = ?", userId, routineFinalId))
            .isEqualTo(1);
    }

    private int count(String table, String column, String value) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?",
            Integer.class, value);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------ HTTP

    private MockHttpServletResponse call(Login login, MockHttpServletRequestBuilder request, String body) throws Exception {
        return call(login, request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 매번 새로 로그인한 토큰을 쓴다. 옛 토큰이 막힌 것을 연결이 막힌 것으로 착각하지 않기 위해서다. */
    private MockHttpServletResponse call(Login login, MockHttpServletRequestBuilder request) throws Exception {
        UserProfileEntity user = users.findById(login.userId()).orElseThrow();
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(user, Map.of(), login.socialAccountId()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
