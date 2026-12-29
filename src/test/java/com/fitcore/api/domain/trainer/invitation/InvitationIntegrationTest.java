package com.fitcore.api.domain.trainer.invitation;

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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.membership.Capacity;
import com.fitcore.api.domain.trainer.membership.MembershipException;
import com.fitcore.api.domain.trainer.membership.TrainerMemberships;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.purge.WithdrawnUserDataPurger;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.error.exception.BusinessException;

/** 실제 보안 필터 체인, 역할 판단, V39 스키마로 초대를 확인한다. 모든 식별자는 합성 값이다. */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.frontend-url=https://fit.test/",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + InvitationIntegrationTest.MASTER_SUBJECT
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class InvitationIntegrationTest {
    static final String MASTER_SUBJECT = "synthetic-master-invitation-test";
    private static final String BASE = "/api/v1/invitations";
    private static final String QR = BASE + "/application-qr";
    private static final String MEMBERS = "/api/trainer/members";
    private static final String RELATIONSHIPS = "/api/trainer/relationships";
    private static final String CONSENT = ConsentPurpose.SERVICE.version();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private SignupInvitation signup;
    @Autowired
    private InvitationService invitations;
    @Autowired
    private InvitationController controller;
    @Autowired
    private InvitationExceptionHandler exceptionHandler;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private TrainerConsent consent;
    @Autowired
    private TokenProvider tokenProvider;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private UserRepository users;
    @Autowired
    private TrainerMemberships memberships;
    @Autowired
    private WithdrawnUserDataPurger purger;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String owner;
    private String ownerIdentity;
    private String trainer;
    private String member;

    @BeforeEach
    void setUp() {
        owner = user("ADMIN", "소유자 별칭");
        ownerIdentity = UUID.randomUUID().toString();
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", MASTER_SUBJECT);
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            ownerIdentity, owner, MASTER_SUBJECT);
        trainer = user("TRAINER", "코치");
        member = user("MEMBER", "회원");
    }

    // ---------------------------------------------------------------- 트레이너 → 회원

    @Test
    void aMemberLinkConnectsOnceWithConsentInOneRequest() throws Exception {
        capacity(trainer, 2);
        MockHttpServletResponse issued = issue(trainer, "MEMBER");
        assertThat(issued.getStatus()).isEqualTo(201);
        assertThat(issued.getHeader("Cache-Control")).isEqualTo("no-store");
        JsonNode link = json(issued);
        String code = link.path("code").asText();
        assertThat(code).matches("[A-Za-z0-9_-]{43}");
        assertThat(link.path("url").asText()).isEqualTo("https://fit.test/invite#code=" + code);
        assertThat(Instant.parse(link.path("expiresAt").asText()))
            .isBetween(Instant.now().plusSeconds(7 * 86_400 - 60), Instant.now().plusSeconds(7 * 86_400 + 1));
        assertThat(rows(trainer)).doesNotContain(code);

        MockHttpServletResponse claimed = claim(member, code, CONSENT);
        assertThat(claimed.getStatus()).isEqualTo(200);
        assertThat(claimed.getHeader("Cache-Control")).isEqualTo("no-store");
        JsonNode body = json(claimed);
        assertThat(body.path("result").asText()).isEqualTo("MEMBER_LINKED");
        assertThat(body.path("reauthenticate").asBoolean(true)).isFalse();
        assertThat(body.path("membership").path("status").asText()).isEqualTo("ACTIVE");
        assertThat(body.path("membership").path("partnerAlias").asText()).isEqualTo("코치");
        String linkId = body.path("membership").path("linkId").asText();
        assertThat(memberships.requireApprovedLink(trainer, member)).isEqualTo(linkId);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(2, 1, 1));
        assertThat(consent.serviceAllowed(member)).isTrue();

        // 응답을 놓쳐 다시 보낸 사람은 같은 결과를 받고, 다른 사람은 쓸 수 없다.
        assertThat(json(claim(member, code, null))).isEqualTo(body);
        assertInvalid(claim(user("MEMBER", null), code, CONSENT));
        assertInvalid(preview(code));
        assertThat(memberships.capacity(trainer).activeCount()).isEqualTo(1);
        assertThat(text(claimed) + text(call(trainer, get(BASE)))).doesNotContain(trainer, member, code);
    }

    @Test
    void aUsedCodeNeverReopensAnEndedLink() throws Exception {
        capacity(trainer, 2);
        String code = code(trainer, "MEMBER");
        String linkId = json(claim(member, code, CONSENT)).path("membership").path("linkId").asText();
        assertThat(call(member, delete("/api/trainer/links/{id}", linkId)).getStatus()).isEqualTo(204);

        assertInvalid(claim(member, code, CONSENT));
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();

        // 새 초대로는 다시 연결된다.
        assertThat(claim(member, code(trainer, "MEMBER"), null).getStatus()).isEqualTo(200);
        assertThat(memberships.requireApprovedLink(trainer, member)).isNotEqualTo(linkId);
    }

    @Test
    void withoutConsentNothingIsUsedAndConsentIsNeverInvented() throws Exception {
        capacity(trainer, 2);
        String code = code(trainer, "MEMBER");

        assertError(claim(member, code, null), 409, "TRAINER_SERVICE_CONSENT_REQUIRED");
        assertError(claim(member, code, "2000-01-01.1"), 409, "HTTP_409");
        assertThat(consent.serviceAllowed(member)).isFalse();
        assertThat(statusOf(trainer, code)).isEqualTo("ACTIVE");

        assertThat(claim(member, code, CONSENT).getStatus()).isEqualTo(200);
    }

    @Test
    void aFullOrUnsetCapacityRollsBackTheConsentAndKeepsTheCode() throws Exception {
        String code = code(trainer, "MEMBER");
        assertError(claim(member, code, CONSENT), 409, "TRAINER_CAPACITY_NOT_SET");
        assertThat(consent.serviceAllowed(member)).isFalse();

        capacity(trainer, 1);
        claim(user("MEMBER", null), code(trainer, "MEMBER"), CONSENT);
        assertError(claim(member, code, CONSENT), 409, "TRAINER_CAPACITY_FULL");
        assertThat(consent.serviceAllowed(member)).isFalse();
        assertThat(count("trainer_memberships", "member_id", member)).isZero();
        assertThat(statusOf(trainer, code)).isEqualTo("ACTIVE");

        capacity(trainer, 2);
        assertThat(claim(member, code, CONSENT).getStatus()).isEqualTo(200);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(2, 2, 0));
    }

    @Test
    void aPendingApplicationIsApprovedByTheLinkAndAnExistingLinkDoesNotSpendIt() throws Exception {
        capacity(trainer, 2);
        JsonNode applied = json(claim(member, qr(trainer), CONSENT)).path("membership");
        assertThat(applied.path("status").asText()).isEqualTo("PENDING");

        JsonNode linked = json(claim(member, code(trainer, "MEMBER"), null)).path("membership");
        assertThat(linked.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(linked.path("applicationId").asText()).isEqualTo(applied.path("applicationId").asText());
        assertThat(count("trainer_memberships", "member_id", member)).isEqualTo(1);

        String spare = code(trainer, "MEMBER");
        assertThat(json(claim(member, spare, null)).path("membership")).isEqualTo(linked);
        assertThat(statusOf(trainer, spare)).isEqualTo("ACTIVE");
        assertThat(claim(user("MEMBER", null), spare, CONSENT).getStatus()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- 동시 요청

    @Test
    void oneCodeHasOneWinnerAndTheLastSeatIsFilledOnce() throws Exception {
        capacity(trainer, 5);
        String shared = code(trainer, "MEMBER");
        List<Callable<Integer>> claims = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String each = user("MEMBER", null);
            claims.add(() -> claim(each, shared, CONSENT).getStatus());
        }
        assertThat(race(claims)).containsExactlyInAnyOrder(200, 404, 404);
        assertThat(memberships.capacity(trainer).activeCount()).isEqualTo(1);

        capacity(trainer, 2);
        List<Callable<Integer>> lastSeat = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String each = user("MEMBER", null);
            String code = code(trainer, "MEMBER");
            lastSeat.add(() -> claim(each, code, CONSENT).getStatus());
        }
        assertThat(race(lastSeat)).containsExactlyInAnyOrder(200, 409, 409);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(2, 2, 0));
    }

    @Test
    void theInvitationAndTheExistingApprovalShareTheLastSeat() throws Exception {
        capacity(trainer, 1);
        String applicationId = json(claim(member, qr(trainer), CONSENT)).path("membership").path("applicationId").asText();
        String invited = user("MEMBER", null);
        String code = code(trainer, "MEMBER");

        assertThat(race(List.<Callable<Integer>>of(
            () -> call(trainer, post(MEMBERS + "/{id}/approve", applicationId)).getStatus(),
            () -> claim(invited, code, CONSENT).getStatus()))).containsExactlyInAnyOrder(200, 409);
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(1, 1, 0));
    }

    @Test
    void revokingAndClaimingAtOnceHasOneWinner() throws Exception {
        capacity(trainer, 1);
        JsonNode link = json(issue(trainer, "MEMBER"));

        List<Integer> statuses = race(List.<Callable<Integer>>of(
            () -> claim(member, link.path("code").asText(), CONSENT).getStatus(),
            () -> revoke(trainer, link.path("invitationId").asText()).getStatus()));

        assertThat(statuses).isIn(List.of(200, 409), List.of(404, 204));
        assertThat(memberships.capacity(trainer).activeCount()).isEqualTo(statuses.get(0) == 200 ? 1 : 0);
    }

    // ---------------------------------------------------------------- 소유자 → 트레이너

    @Test
    void theOwnersLinkMakesATrainerExactlyLikeAnAppointment() throws Exception {
        String code = code(owner, "TRAINER");
        JsonNode preview = json(preview(code));
        assertThat(preview.path("kind").asText()).isEqualTo("TRAINER");
        assertThat(preview.path("inviterName").asText()).isEqualTo("Fit Core");
        String oldToken = token(member);

        JsonNode body = json(claim(member, code, null));

        assertThat(body.path("result").asText()).isEqualTo("TRAINER_GRANTED");
        assertThat(body.path("reauthenticate").asBoolean()).isTrue();
        assertThat(body.path("membership").isNull()).isTrue();
        assertThat(role(member)).isEqualTo("TRAINER");
        assertThat(memberships.capacity(member)).isEqualTo(new Capacity(10, 0, 10));
        assertThat(jdbc.queryForList("SELECT audit_action FROM account_audit_logs WHERE actor_user_id = ?"
            + " AND target_user_id = ?", String.class, owner, member)).containsExactly("TRAINER_GRANTED");
        assertThat(mockMvc.perform(get(MEMBERS).header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + oldToken))
            .andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(call(member, get(MEMBERS)).getStatus()).isEqualTo(200);
        assertInvalid(claim(user("MEMBER", null), code, null));
        assertThat(json(call(owner, get(BASE))).findValuesAsText("status")).containsExactly("COMPLETED");
    }

    @Test
    void onlyTheOwnerInvitesTrainersAndOnlyTrainersAndTheOwnerInviteMembers() throws Exception {
        String delegated = user("ADMIN", null);
        for (String other : List.of(trainer, member, delegated)) {
            assertThat(issue(other, "TRAINER").getStatus()).isEqualTo(403);
        }
        for (String other : List.of(member, delegated)) {
            assertThat(issue(other, "MEMBER").getStatus()).isEqualTo(403);
            assertThat(call(other, get(QR)).getStatus()).isEqualTo(403);
            assertThat(call(other, post(QR)).getStatus()).isEqualTo(403);
            assertThat(call(other, delete(QR)).getStatus()).isEqualTo(403);
        }
        for (String other : List.of(member, delegated)) {
            assertThat(call(other, get(BASE)).getStatus()).isEqualTo(403);
        }
        for (String kind : List.of("\"ADMIN\"", "\"APPLICATION\"", "null")) {
            assertError(call(owner, json(post(BASE), "{\"kind\":" + kind + "}")), 400, "C001");
        }
        assertThat(count("invitations", "actor_id", owner)).isZero();

        // 소유자는 트레이너로도 일하므로 자기 회원을 직접 초대한다. 역할은 ADMIN 그대로다.
        String forMember = code(owner, "MEMBER");
        JsonNode linked = json(claim(member, forMember, CONSENT));
        assertThat(linked.path("result").asText()).isEqualTo("MEMBER_LINKED");
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(owner);
        assertThat(role(owner)).isEqualTo("ADMIN");
        assertInvalid(claim(user("MEMBER", null), forMember, CONSENT));
        assertThat(json(claim(user("MEMBER", null), qr(owner), CONSENT)).path("result").asText())
            .isEqualTo("APPLICATION_PENDING");
    }

    @Test
    void ownersAdminsAndTrainersCannotClaimAndTheCodeStaysUnused() throws Exception {
        capacity(trainer, 5);
        String forTrainer = code(owner, "TRAINER");
        String forMember = code(trainer, "MEMBER");
        String qr = qr(trainer);
        for (String other : List.of(owner, trainer, user("ADMIN", null), user("TRAINER", null))) {
            String before = role(other);
            for (String code : List.of(forTrainer, forMember, qr)) {
                assertError(claim(other, code, CONSENT), 403, "ACCOUNT_ACCESS_DENIED");
            }
            assertThat(role(other)).isEqualTo(before);
        }
        assertThat(statusOf(owner, forTrainer)).isEqualTo("ACTIVE");
        assertThat(statusOf(trainer, forMember)).isEqualTo("ACTIVE");
    }

    @Test
    void theOwnersOwnAccountIsNeverChangedEvenBeforeItIsAnAdmin() throws Exception {
        String code = code(owner, "TRAINER");
        String recreated = user("MEMBER", null);
        String forMember = code(trainer, "MEMBER");
        capacity(trainer, 5);
        jdbc.update("UPDATE social_accounts SET user_id = ? WHERE id = ?", recreated, ownerIdentity);

        // 소유자의 카카오 계정이 옮겨졌으므로 예전 소유자의 초대는 끝났고, 새 계정은 어떤 초대도 쓸 수 없다.
        assertThat(claim(recreated, code, null).getStatus()).isEqualTo(403);
        assertThat(claim(recreated, forMember, CONSENT).getStatus()).isEqualTo(403);
        assertThatThrownBy(() -> signupClaim(forMember, recreated)).isInstanceOf(BusinessException.class);
        assertInvalid(claim(member, code, null));
        assertThat(role(recreated)).isEqualTo("MEMBER");
    }

    // ---------------------------------------------------------------- 철회와 만료

    @Test
    void revokedExpiredAndUnknownCodesLookTheSame() throws Exception {
        capacity(trainer, 5);
        JsonNode revoked = json(issue(trainer, "MEMBER"));
        String id = revoked.path("invitationId").asText();
        assertThat(revoke(user("TRAINER", null), id).getStatus()).isEqualTo(404);
        assertThat(revoke(member, id).getStatus()).isEqualTo(404);
        for (int i = 0; i < 2; i++) {
            assertThat(revoke(trainer, id).getStatus()).isEqualTo(204);
        }
        String expired = code(trainer, "MEMBER");
        jdbc.update("UPDATE invitations SET expires_at = ? WHERE code_hash = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), InvitationCodes.hash(expired));

        for (String code : List.of(revoked.path("code").asText(), expired, InvitationCodes.generate(), "", "short",
            "x".repeat(10_000))) {
            assertInvalid(preview(code));
            assertInvalid(claim(user("MEMBER", null), code, CONSENT));
        }
        assertThat(call(member, json(post(BASE + "/claim"), "{}")).getStatus()).isEqualTo(404);
        assertThat(call(member, json(post(BASE + "/claim"), "{")).getStatus()).isEqualTo(400);
        assertThat(statusOf(trainer, expired)).isEqualTo("EXPIRED");

        JsonNode used = json(issue(trainer, "MEMBER"));
        claim(member, used.path("code").asText(), CONSENT);
        assertError(revoke(trainer, used.path("invitationId").asText()), 409, "INVITATION_ALREADY_USED");
        assertThat(memberships.approvedTrainerIds(member)).containsExactly(trainer);
    }

    @Test
    void anIssuersCodesDieWithTheirRoleAndDoNotComeBack() throws Exception {
        capacity(trainer, 5);
        String code = code(trainer, "MEMBER");
        String qr = qr(trainer);
        String forTrainer = code(owner, "TRAINER");
        for (String issuer : List.of(trainer, owner)) {
            String role = role(issuer);
            changeAccount(issuer, role, "BANNED");
            changeAccount(issuer, role, "ACTIVE");
        }

        for (String dead : List.of(code, qr, forTrainer)) {
            assertInvalid(preview(dead));
            assertInvalid(claim(member, dead, CONSENT));
        }
        assertError(call(trainer, get(QR)), 404, "INVITATION_NOT_FOUND");
        assertThat(statusOf(trainer, code)).isEqualTo("REVOKED");
        String next = qr(trainer);
        assertThat(claim(member, next, CONSENT).getStatus()).isEqualTo(200);
        assertInvalid(claim(user("MEMBER", null), qr, CONSENT));
    }

    // ---------------------------------------------------------------- 회원 신청 QR

    @Test
    void theQrIsReusableAndOnlyMakesApplicationsTheTrainerApproves() throws Exception {
        capacity(trainer, 1);
        assertError(call(trainer, get(QR)), 404, "INVITATION_NOT_FOUND");
        MockHttpServletResponse created = call(trainer, post(QR));
        assertThat(created.getStatus()).isEqualTo(201);
        String code = json(created).path("code").asText();
        assertThat(json(created).path("url").asText()).isEqualTo("https://fit.test/invite#code=" + code);
        assertThat(json(call(trainer, get(QR)))).isEqualTo(json(created));
        assertThat(json(preview(code)).path("expiresAt").isNull()).isTrue();
        assertThat(json(preview(code)).path("inviterName").asText()).isEqualTo("코치");

        String second = user("MEMBER", null);
        JsonNode first = json(claim(member, code, CONSENT));
        assertThat(first.path("result").asText()).isEqualTo("APPLICATION_PENDING");
        assertThat(first.path("membership").path("linkId").isNull()).isTrue();
        assertThat(json(claim(member, code, null))).isEqualTo(first);
        String secondId = json(claim(second, code, CONSENT)).path("membership").path("applicationId").asText();
        assertThat(memberships.approvedTrainerIds(member)).isEmpty();
        assertThat(count("trainer_links", "trainer_id", trainer)).isZero();
        assertThat(json(call(trainer, get(MEMBERS)))).hasSize(2);

        String firstId = first.path("membership").path("applicationId").asText();
        assertThat(call(trainer, post(MEMBERS + "/{id}/approve", firstId)).getStatus()).isEqualTo(200);
        assertError(call(trainer, post(MEMBERS + "/{id}/approve", secondId)), 409, "TRAINER_CAPACITY_FULL");
        assertThat(json(claim(member, code, null)).path("result").asText()).isEqualTo("MEMBER_LINKED");

        assertThat(call(trainer, post(MEMBERS + "/{id}/reject", secondId)).getStatus()).isEqualTo(200);
        assertThat(json(claim(second, code, null)).path("membership").path("applicationId").asText())
            .isNotEqualTo(secondId);
        assertThat(json(call(trainer, get(BASE)))).isEmpty();
    }

    @Test
    void replacingOrRevokingTheQrKillsTheOldOneForever() throws Exception {
        String first = qr(trainer);
        String second = qr(trainer);
        assertInvalid(claim(member, first, CONSENT));
        assertThat(json(preview(second)).path("kind").asText()).isEqualTo("APPLICATION");

        for (int i = 0; i < 2; i++) {
            assertThat(call(trainer, delete(QR)).getStatus()).isEqualTo(204);
        }
        assertError(call(trainer, get(QR)), 404, "INVITATION_NOT_FOUND");
        assertInvalid(preview(second));
        assertInvalid(claim(member, second, CONSENT));

        assertThat(race(List.<Callable<Integer>>of(
            () -> call(trainer, post(QR)).getStatus(), () -> call(trainer, post(QR)).getStatus()))).containsOnly(201);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invitations WHERE actor_id = ? AND revoked_at IS NULL",
            Integer.class, trainer)).isEqualTo(1);
        String qrId = json(call(trainer, get(QR))).path("invitationId").asText();
        assertThat(revoke(trainer, qrId).getStatus()).isEqualTo(404);
    }

    // ---------------------------------------------------------------- 가입

    @Test
    void theSignupBeanIsFoundByNameAndNeedsTheSignupTransaction() throws Exception {
        assertThat(context.getBean("signupInvitation")).isSameAs(signup);
        String code = code(owner, "TRAINER");
        assertThatThrownBy(() -> signup.claim(code, member)).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(role(member)).isEqualTo("MEMBER");
    }

    @Test
    void signingUpWithATrainerLinkCreatesATrainerWhoCanLogIn() throws Exception {
        String code = code(owner, "TRAINER");
        String created = signUp(code);

        assertThat(role(created)).isEqualTo("TRAINER");
        assertThat(memberships.capacity(created).maxMembers()).isEqualTo(10);
        assertThat(call(created, get(MEMBERS)).getStatus()).isEqualTo(200);
        assertThatThrownBy(() -> signUp(code)).isInstanceOf(InvitationException.class);
    }

    @Test
    void aFailedSignupLeavesNoAccountAndAnUnusedCode() throws Exception {
        capacity(trainer, 1);
        String code = code(trainer, "MEMBER");
        long before = users.count();
        for (String bad : List.of("", "short", InvitationCodes.generate())) {
            assertThatThrownBy(() -> signUp(bad)).isInstanceOfSatisfying(InvitationException.class,
                e -> assertThat(e.getCode()).isEqualTo("INVITATION_INVALID"));
        }
        assertThatThrownBy(() -> signUp(null)).isInstanceOf(InvitationException.class);
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            signup.claim(code, newUser(null));
            throw new IllegalStateException("later signup step");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(users.count()).isEqualTo(before);
        assertThat(statusOf(trainer, code)).isEqualTo("ACTIVE");

        claim(member, code(trainer, "MEMBER"), CONSENT);
        long full = users.count();
        assertThatThrownBy(() -> signUp(code)).isInstanceOfSatisfying(MembershipException.class,
            e -> assertThat(e.getCode()).isEqualTo("TRAINER_CAPACITY_FULL"));
        assertThat(users.count()).isEqualTo(full);
        assertThat(statusOf(trainer, code)).isEqualTo("ACTIVE");
    }

    @Test
    void signingUpWithAMemberLinkReservesItUntilTheNewMemberConsents() throws Exception {
        capacity(trainer, 1);
        String code = code(trainer, "MEMBER");
        jdbc.update("UPDATE invitations SET expires_at = ? WHERE code_hash = ?",
            LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5), InvitationCodes.hash(code));
        String created = signUp(code);

        assertThat(consent.serviceAllowed(created)).isFalse();
        assertThat(count("trainer_memberships", "member_id", created)).isZero();
        assertThat(statusOf(trainer, code)).isEqualTo("CLAIMED");
        assertInvalid(preview(code));
        assertInvalid(claim(member, code, CONSENT));
        assertThat(json(call(member, get(BASE + "/pending")))).isEmpty();

        JsonNode waiting = json(call(created, get(BASE + "/pending")));
        assertThat(waiting).hasSize(1);
        assertThat(waiting.get(0).path("inviterName").asText()).isEqualTo("코치");
        assertThat(Instant.parse(waiting.get(0).path("expiresAt").asText()))
            .isAfter(Instant.now().plusSeconds(23 * 3600));
        String id = waiting.get(0).path("invitationId").asText();
        assertError(accept(member, id, CONSENT), 404, "INVITATION_NOT_FOUND");
        assertError(accept(created, id, null), 409, "TRAINER_SERVICE_CONSENT_REQUIRED");

        JsonNode accepted = json(accept(created, id, CONSENT));
        assertThat(accepted.path("result").asText()).isEqualTo("MEMBER_LINKED");
        assertThat(memberships.approvedTrainerIds(created)).containsExactly(trainer);
        assertThat(json(accept(created, id, null))).isEqualTo(accepted);
        assertThat(json(call(created, get(BASE + "/pending")))).isEmpty();
        assertThat(statusOf(trainer, code)).isEqualTo("COMPLETED");
    }

    @Test
    void aReservationCanBeFinishedWithTheCodeButNotAfterRevocationSuspensionOrExpiry() throws Exception {
        capacity(trainer, 5);
        String finished = code(trainer, "MEMBER");
        assertThat(claim(signUp(finished), finished, CONSENT).getStatus()).isEqualTo(200);

        String revoked = code(trainer, "MEMBER");
        String first = signUp(revoked);
        String firstId = pendingId(first);
        assertThat(revoke(trainer, firstId).getStatus()).isEqualTo(204);

        String second = signUp(code(trainer, "MEMBER"));
        String secondId = pendingId(second);
        changeAccount(second, "MEMBER", "BANNED");
        changeAccount(second, "MEMBER", "ACTIVE");

        String third = signUp(code(trainer, "MEMBER"));
        String thirdId = pendingId(third);
        jdbc.update("UPDATE invitations SET expires_at = ? WHERE invitation_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), thirdId);

        for (List<String> ended : List.of(List.of(first, firstId), List.of(second, secondId), List.of(third, thirdId))) {
            assertThat(json(call(ended.get(0), get(BASE + "/pending")))).isEmpty();
            assertInvalid(accept(ended.get(0), ended.get(1), CONSENT));
        }
        assertThat(memberships.capacity(trainer).activeCount()).isEqualTo(1);
    }

    @Test
    void signingUpWithTheQrOnlyChecksIt() throws Exception {
        String qr = qr(trainer);
        String created = signUp(qr);
        assertThat(count("trainer_memberships", "member_id", created)).isZero();
        assertThat(json(claim(created, qr, CONSENT)).path("result").asText()).isEqualTo("APPLICATION_PENDING");
        call(trainer, delete(QR));
        assertThatThrownBy(() -> signUp(qr)).isInstanceOf(InvitationException.class);
    }

    @Test
    void twoSignupsCannotShareOneLink() throws Exception {
        String code = code(owner, "TRAINER");
        Callable<Boolean> attempt = () -> {
            try {
                signUp(code);
                return true;
            } catch (InvitationException e) {
                return false;
            }
        };
        assertThat(race(List.of(attempt, attempt, attempt))).containsExactlyInAnyOrder(true, false, false);
    }

    // ---------------------------------------------------------------- QR 가입의 남은 동의

    @Test
    void aQrSignupWaitsForConsentAndThenOnlyMakesOneApplication() throws Exception {
        capacity(trainer, 1);
        String code = qr(trainer);
        String created = signUp(code);

        // 가입만으로는 신청, 연결, 동의, 자리 중 아무것도 생기지 않고, 남긴 기록에 코드나 해시도 없다.
        assertThat(count("trainer_memberships", "member_id", created) + count("trainer_links", "member_id", created)
            + count("trainer_privacy_consents", "user_id", created)).isZero();
        assertThat(memberships.capacity(trainer)).isEqualTo(new Capacity(1, 0, 1));
        assertThat(json(call(trainer, get(MEMBERS)))).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM invitation_qr_signups WHERE user_id = ?", created).toString())
            .contains(created).doesNotContain(code, InvitationCodes.hash(code));

        MockHttpServletResponse listed = call(created, get(BASE + "/pending"));
        assertThat(listed.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(text(listed)).doesNotContain(code, trainer, created);
        JsonNode waiting = json(listed);
        assertThat(waiting).hasSize(1);
        assertThat(fields(waiting.get(0))).containsExactlyInAnyOrder("invitationId", "kind", "inviterName", "expiresAt");
        assertThat(waiting.get(0).path("kind").asText()).isEqualTo("APPLICATION");
        assertThat(waiting.get(0).path("inviterName").asText()).isEqualTo("코치");
        assertThat(waiting.get(0).path("expiresAt").isNull()).isTrue();
        String id = waiting.get(0).path("invitationId").asText();

        assertError(accept(created, id, null), 409, "TRAINER_SERVICE_CONSENT_REQUIRED");
        assertError(accept(created, id, "2000-01-01.1"), 409, "HTTP_409");
        assertThat(count("trainer_memberships", "member_id", created)).isZero();
        assertThat(pendingId(created)).isEqualTo(id);

        JsonNode accepted = json(accept(created, id, CONSENT));
        assertThat(accepted.path("result").asText()).isEqualTo("APPLICATION_PENDING");
        assertThat(accepted.path("membership").path("status").asText()).isEqualTo("PENDING");
        assertThat(accepted.path("membership").path("linkId").isNull()).isTrue();
        assertThat(consent.serviceAllowed(created)).isTrue();
        assertThat(memberships.approvedTrainerIds(created)).isEmpty();
        assertThat(memberships.capacity(trainer).activeCount()).isZero();
        assertThat(json(call(created, get(BASE + "/pending")))).isEmpty();

        // 다시 보내도 같은 신청이다. 이미 낸 신청은 QR 을 바꿔도 남는다.
        assertThat(json(accept(created, id, null))).isEqualTo(accepted);
        qr(trainer);
        assertThat(json(accept(created, id, CONSENT))).isEqualTo(accepted);
        assertThat(count("trainer_memberships", "member_id", created)).isEqualTo(1);

        String applicationId = accepted.path("membership").path("applicationId").asText();
        assertThat(call(trainer, post(MEMBERS + "/{id}/approve", applicationId)).getStatus()).isEqualTo(200);
        assertThat(memberships.approvedTrainerIds(created)).containsExactly(trainer);
        assertThat(json(accept(created, id, null)).path("result").asText()).isEqualTo("MEMBER_LINKED");
    }

    @Test
    void aMemberReservationHasTheSamePendingFieldsWithItsOwnKind() throws Exception {
        capacity(trainer, 1);
        JsonNode waiting = json(call(signUp(code(trainer, "MEMBER")), get(BASE + "/pending")));
        assertThat(waiting).hasSize(1);
        assertThat(fields(waiting.get(0))).containsExactlyInAnyOrder("invitationId", "kind", "inviterName", "expiresAt");
        assertThat(waiting.get(0).path("kind").asText()).isEqualTo("MEMBER");
        assertThat(waiting.get(0).path("expiresAt").isNull()).isFalse();
    }

    @Test
    void onlyAnAccountThatSignedUpWithTheQrCanAcceptIt() throws Exception {
        String other = user("TRAINER", "다른 코치");
        String code = qr(trainer);
        String created = signUp(code);
        String sameQr = signUp(code);
        String otherQr = signUp(qr(other));
        String id = pendingId(created);
        assertThat(pendingId(sameQr)).isEqualTo(id);
        assertThat(pendingId(otherQr)).isNotEqualTo(id);

        assertThat(json(call(member, get(BASE + "/pending")))).isEmpty();
        for (String stranger : List.of(member, otherQr)) {
            assertError(accept(stranger, id, CONSENT), 404, "INVITATION_NOT_FOUND");
            assertThat(consent.serviceAllowed(stranger)).isFalse();
        }
        assertError(accept(trainer, id, CONSENT), 403, "ACCOUNT_ACCESS_DENIED");
        assertThat(count("trainer_memberships", "trainer_id", trainer)).isZero();

        // 같은 QR 로 가입한 두 사람은 서로의 결과에 영향을 주지 않는다.
        assertThat(accept(created, id, CONSENT).getStatus()).isEqualTo(200);
        assertThat(pendingId(sameQr)).isEqualTo(id);
        assertThat(accept(sameQr, id, CONSENT).getStatus()).isEqualTo(200);
        assertThat(count("trainer_memberships", "trainer_id", trainer)).isEqualTo(2);
    }

    @Test
    void aQrReferenceEndsWithItsQrItsIssuerOrItsAccount() throws Exception {
        String rotated = signUp(qr(trainer));
        String rotatedId = pendingId(rotated);
        String revoked = signUp(qr(trainer));
        String revokedId = pendingId(revoked);
        assertThat(call(trainer, delete(QR)).getStatus()).isEqualTo(204);

        String code = qr(trainer);
        String suspended = signUp(code);
        String suspendedId = pendingId(suspended);
        changeAccount(suspended, "MEMBER", "BANNED");
        changeAccount(suspended, "MEMBER", "ACTIVE");
        assertThat(json(call(suspended, get(BASE + "/pending")))).isEmpty();
        assertInvalid(accept(suspended, suspendedId, CONSENT));

        String issuerSuspended = signUp(code);
        String issuerSuspendedId = pendingId(issuerSuspended);
        changeAccount(trainer, "TRAINER", "BANNED");
        changeAccount(trainer, "TRAINER", "ACTIVE");

        for (List<String> ended : List.of(List.of(rotated, rotatedId), List.of(revoked, revokedId),
            List.of(suspended, suspendedId), List.of(issuerSuspended, issuerSuspendedId))) {
            assertThat(json(call(ended.get(0), get(BASE + "/pending")))).isEmpty();
            assertInvalid(accept(ended.get(0), ended.get(1), CONSENT));
            assertThat(consent.serviceAllowed(ended.get(0))).isFalse();
        }
        assertThat(count("trainer_memberships", "trainer_id", trainer)).isZero();
    }

    @Test
    void anAcceptedReferenceNeverReopensAnEndedApplication() throws Exception {
        String created = signUp(qr(trainer));
        String id = pendingId(created);
        String applicationId = json(accept(created, id, CONSENT)).path("membership").path("applicationId").asText();
        assertThat(call(trainer, post(MEMBERS + "/{id}/reject", applicationId)).getStatus()).isEqualTo(200);

        assertInvalid(accept(created, id, CONSENT));
        assertThat(json(call(created, get(BASE + "/pending")))).isEmpty();
        assertThat(count("trainer_memberships", "member_id", created)).isEqualTo(1);
    }

    @Test
    void aFailedQrSignupLeavesNoReference() throws Exception {
        String code = qr(trainer);
        long before = users.count();
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            signup.claim(code, newUser(null));
            throw new IllegalStateException("later signup step");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(users.count()).isEqualTo(before);
        String qrId = json(call(trainer, get(QR))).path("invitationId").asText();
        assertThat(count("invitation_qr_signups", "invitation_id", qrId)).isZero();
    }

    @Test
    void theExistingMembershipRoutesCannotUseTheQrOrItsReference() throws Exception {
        capacity(trainer, 5);
        String code = qr(trainer);
        String created = signUp(code);
        String id = pendingId(created);
        privacy.grant(created, ConsentPurpose.SERVICE, CONSENT);

        assertThat(applyWithJoinCode(created, code).getStatus()).isEqualTo(404);
        assertThat(call(trainer, post(MEMBERS + "/{id}/approve", id)).getStatus()).isEqualTo(404);
        assertThat(call(trainer, post(MEMBERS + "/{id}/reject", id)).getStatus()).isEqualTo(404);
        assertThat(call(created, delete(MEMBERS + "/applications/{id}", id)).getStatus()).isEqualTo(404);
        assertThat(count("trainer_memberships", "member_id", created) + count("trainer_links", "member_id", created))
            .isZero();
        assertThat(pendingId(created)).isEqualTo(id);

        // 참여 코드로 먼저 신청했으면 새 신청을 더 만들지 않고 그 신청을 돌려주며 끝난다.
        String joinCode = json(call(trainer, post(MEMBERS + "/code"))).path("code").asText();
        JsonNode applied = json(applyWithJoinCode(created, joinCode));
        assertThat(applied.path("status").asText()).isEqualTo("PENDING");
        JsonNode accepted = json(accept(created, id, null));
        assertThat(accepted.path("result").asText()).isEqualTo("APPLICATION_PENDING");
        assertThat(accepted.path("membership")).isEqualTo(applied);
        assertThat(count("trainer_memberships", "member_id", created)).isEqualTo(1);
        assertThat(json(call(created, get(BASE + "/pending")))).isEmpty();
    }

    @Test
    void competingAcceptsMakeOneApplicationAndARotationHasOneWinner() throws Exception {
        String code = qr(trainer);
        String created = signUp(code);
        String late = signUp(code);
        String id = pendingId(created);
        Callable<String> attempt =
            () -> json(accept(created, id, CONSENT)).path("membership").path("applicationId").asText();
        assertThat(race(List.of(attempt, attempt, attempt)).stream().distinct().toList())
            .hasSize(1).doesNotContain("");
        assertThat(count("trainer_memberships", "member_id", created)).isEqualTo(1);

        List<Integer> statuses = race(List.<Callable<Integer>>of(
            () -> accept(late, id, CONSENT).getStatus(), () -> call(trainer, post(QR)).getStatus()));
        assertThat(statuses).isIn(List.of(200, 201), List.of(404, 201));
        assertThat(count("trainer_memberships", "member_id", late)).isEqualTo(statuses.get(0) == 200 ? 1 : 0);
        assertThat(consent.serviceAllowed(late)).isEqualTo(statuses.get(0) == 200);
    }

    // ---------------------------------------------------------------- 일시 중지와 트레이너 변경 (V38)

    @Test
    void noInvitationRestartsAPausedRelationship() throws Exception {
        capacity(trainer, 2);
        String qr = qr(trainer);
        String created = signUp(qr);
        String id = pendingId(created);
        String used = code(trainer, "MEMBER");
        String linkId = json(claim(created, used, CONSENT)).path("membership").path("linkId").asText();
        assertThat(call(trainer, post(RELATIONSHIPS + "/{id}/pause", linkId)).getStatus()).isEqualTo(200);

        String fresh = code(trainer, "MEMBER");
        for (String code : List.of(used, fresh, qr)) {
            assertError(claim(created, code, CONSENT), 409, "TRAINER_RELATIONSHIP_PAUSED");
        }
        assertError(accept(created, id, CONSENT), 409, "TRAINER_RELATIONSHIP_PAUSED");
        assertThat(statusOf(trainer, fresh)).isEqualTo("ACTIVE");
        assertThat(memberships.approvedTrainerIds(created)).isEmpty();
        assertThat(memberships.capacity(trainer).activeCount()).isZero();
        assertThat(count("trainer_links", "member_id", created)).isEqualTo(1);
        assertThat(count("trainer_memberships", "member_id", created)).isEqualTo(1);

        assertThat(call(created, json(post(RELATIONSHIPS + "/{id}/resume", linkId), objectMapper.writeValueAsString(
            Map.of("confirmed", true, "noticeVersion", CONSENT)))).getStatus()).isEqualTo(200);
        assertThat(memberships.requireApprovedLink(trainer, created)).isEqualTo(linkId);
    }

    @Test
    void anotherTrainersInvitationNeedsTheMembersTransferAndTheApproval() throws Exception {
        String other = user("TRAINER", "다른 코치");
        capacity(trainer, 1);
        capacity(other, 1);
        String created = signUp(qr(other));
        String id = pendingId(created);
        String linkId = json(claim(created, code(trainer, "MEMBER"), CONSENT))
            .path("membership").path("linkId").asText();

        // 회원 초대로는 지금 트레이너를 바꿀 수 없고, 중지한 트레이너도 지금 트레이너다.
        String direct = code(other, "MEMBER");
        assertError(claim(created, direct, null), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertThat(call(trainer, post(RELATIONSHIPS + "/{id}/pause", linkId)).getStatus()).isEqualTo(200);
        assertError(claim(created, direct, null), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertThat(statusOf(other, direct)).isEqualTo("ACTIVE");
        assertThat(count("trainer_memberships", "trainer_id", other)).isZero();

        // QR 은 신청만 만든다. 회원이 변경을 승인하기 전에는 새 트레이너도 승인할 수 없다.
        String applicationId = json(accept(created, id, null)).path("membership").path("applicationId").asText();
        assertError(call(other, post(MEMBERS + "/{id}/approve", applicationId)), 409, "TRAINER_MEMBER_HAS_TRAINER");
        assertThat(call(created, json(post(RELATIONSHIPS + "/transfers"), objectMapper.writeValueAsString(
            Map.of("applicationId", applicationId, "fromLinkId", linkId, "confirmed", true)))).getStatus())
            .isEqualTo(200);

        // 변경을 승인했어도 정원은 그대로 지켜지고, 실패하면 예전 연결이 남는다.
        String seated = user("MEMBER", null);
        String seat = json(claim(seated, direct, CONSENT)).path("membership").path("linkId").asText();
        assertError(call(other, post(MEMBERS + "/{id}/approve", applicationId)), 409, "TRAINER_CAPACITY_FULL");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_links WHERE link_id = ? AND revoked_at IS NULL",
            Integer.class, linkId)).isEqualTo(1);
        assertThat(call(seated, delete("/api/trainer/links/{id}", seat)).getStatus()).isEqualTo(204);
        assertThat(call(other, post(MEMBERS + "/{id}/approve", applicationId)).getStatus()).isEqualTo(200);
        assertThat(memberships.approvedTrainerIds(created)).containsExactly(other);
        assertThat(json(accept(created, id, null)).path("result").asText()).isEqualTo("MEMBER_LINKED");
    }

    @Test
    void twoTrainersLinksUsedAtOnceConnectOnlyOne() throws Exception {
        String other = user("TRAINER", "다른 코치");
        capacity(trainer, 1);
        capacity(other, 1);
        String first = code(trainer, "MEMBER");
        String second = code(other, "MEMBER");
        assertThat(race(List.<Callable<Integer>>of(() -> claim(member, first, CONSENT).getStatus(),
            () -> claim(member, second, CONSENT).getStatus()))).containsExactlyInAnyOrder(200, 409);
        assertThat(memberships.approvedTrainerIds(member)).hasSize(1);
    }

    // ---------------------------------------------------------------- 샌드박스, 탈퇴, 스키마, 공개 경로

    @Test
    void sandboxAccountsCanNeitherIssueNorClaim() throws Exception {
        capacity(trainer, 5);
        String forTrainer = code(owner, "TRAINER");
        String forMember = code(trainer, "MEMBER");
        String coach = sandbox("TRAINER", "TRAINER");
        String synthetic = sandbox("MEMBER", "MEMBER_1");

        assertThatThrownBy(() -> signedIn(coach, () -> invitations.issue(InvitationKind.MEMBER)))
            .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> signedIn(coach, invitations::replaceApplicationQr)).isInstanceOf(BusinessException.class);
        for (String code : List.of(forTrainer, forMember)) {
            assertThatThrownBy(() -> signedIn(synthetic, () -> invitations.claim(code, CONSENT)))
                .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> signupClaim(code, synthetic)).isInstanceOf(BusinessException.class);
        }
        String forApplication = qr(trainer);
        assertThatThrownBy(() -> signupClaim(forApplication, synthetic)).isInstanceOf(BusinessException.class);
        assertThat(role(synthetic)).isEqualTo("MEMBER");
        assertThat(count("invitations", "actor_id", coach) + count("invitations", "user_id", synthetic)).isZero();
        assertThat(count("invitation_qr_signups", "user_id", synthetic)).isZero();

        // 헤더로 합성 계정을 고른 소유자의 요청은 필터가 경로에서 막는다.
        assertThat(call(owner, post(QR).header("X-FitCore-Sandbox", "TRAINER")).getStatus()).isEqualTo(403);
    }

    @Test
    void aUsedCodeStaysUsedAfterItsMemberIsPurgedAndGoesWithItsIssuer() throws Exception {
        capacity(trainer, 5);
        String code = code(trainer, "MEMBER");
        claim(member, code, CONSENT);
        purge(member);
        assertThat(statusOf(trainer, code)).isEqualTo("COMPLETED");
        assertInvalid(claim(user("MEMBER", null), code, CONSENT));

        String qr = qr(trainer);
        String gone = signUp(qr);
        String left = signUp(qr);
        purge(gone);
        assertThat(count("invitation_qr_signups", "user_id", gone)).isZero();
        assertThat(count("invitation_qr_signups", "user_id", left)).isEqualTo(1);
        purge(trainer);
        assertThat(count("invitations", "actor_id", trainer)).isZero();
        assertThat(count("invitation_qr_signups", "user_id", left)).isZero();
        assertThat(json(call(left, get(BASE + "/pending")))).isEmpty();
        assertInvalid(claim(user("MEMBER", null), code, CONSENT));
    }

    @Test
    void theSchemaItselfRefusesASecondOpenQrAndARevokedCompletion() throws Exception {
        qr(trainer);
        String code = code(trainer, "MEMBER");
        String hash = InvitationCodes.hash(code);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO invitations (invitation_id, kind, actor_id, actor_epoch,"
                + " code_hash, qr_code, open_qr, created_at) VALUES (?, 'APPLICATION', ?, 1, ?, ?, 1, ?)",
            UUID.randomUUID().toString(), trainer, "0".repeat(64), "q".repeat(43), LocalDateTime.of(2026, 12, 29, 0, 0)))
            .isInstanceOf(DataIntegrityViolationException.class);
        for (String broken : List.of("completed_at = created_at", "expires_at = NULL", "kind = 'ADMIN'",
            "qr_code = 'x'", "claimed_at = created_at, completed_at = created_at, revoked_at = created_at")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE invitations SET " + broken + " WHERE code_hash = ?", hash))
                .as(broken).isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void everythingButThePreviewNeedsALoginAndThePreviewDoesNotUseOne() throws Exception {
        String id = UUID.randomUUID().toString();
        for (MockHttpServletRequestBuilder request : List.of(
            json(post(BASE), "{\"kind\":\"MEMBER\"}"), get(BASE), delete(BASE + "/{id}", id),
            get(QR), post(QR), delete(QR), json(post(BASE + "/claim"), "{\"code\":\"x\"}"), get(BASE + "/pending"),
            json(post(BASE + "/{id}/accept", id), "{}"))) {
            assertThat(mockMvc.perform(request).andReturn().getResponse().getStatus()).isEqualTo(401);
        }

        // 보안 설정은 다른 모듈이 연다. 여기서는 로그인 없이도 컨트롤러가 답하는지만 본다.
        MockMvc open = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(exceptionHandler).build();
        String code = code(trainer, "MEMBER");
        SecurityContextHolder.clearContext();
        MockHttpServletResponse preview = open.perform(json(post(BASE + "/preview"), "{\"code\":\"" + code + "\"}"))
            .andReturn().getResponse();
        assertThat(preview.getStatus()).isEqualTo(200);
        assertThat(preview.getHeader("Cache-Control")).isEqualTo("no-store");
        List<String> fields = new ArrayList<>();
        json(preview).fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("kind", "inviterName", "expiresAt");
        assertThat(statusOf(trainer, code)).isEqualTo("ACTIVE");
    }

    @Test
    void codesDoNotLeakThroughToString() throws Exception {
        String code = InvitationCodes.generate();
        assertThat(List.of(new InvitationViews.PreviewRequest(code), new InvitationViews.ClaimRequest(code, CONSENT),
            new InvitationViews.Issued("id", InvitationKind.MEMBER, code, "u#" + code, Instant.now()),
            new InvitationViews.ApplicationQr("id", code, "u#" + code, Instant.now())).toString()).doesNotContain(code);
    }

    // ---------------------------------------------------------------- helpers

    private String newUser(String nickname) {
        return users.save(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").name("SECRET name").nickname(nickname).build()).getUserId();
    }

    private String user(String role, String nickname) {
        String userId = new TransactionTemplate(transactionManager).execute(status -> newUser(nickname));
        changeAccount(userId, role, "ACTIVE");
        return userId;
    }

    private String sandbox(String role, String persona) {
        String userId = user(role, null);
        jdbc.update("UPDATE user_profiles SET sandbox_owner_id = ?, sandbox_persona = ? WHERE user_id = ?",
            owner, persona, userId);
        return userId;
    }

    /** 가입 모듈과 같은 기본 격리 수준의 한 트랜잭션. 사용자 행은 아직 flush 하지 않았다. */
    private String signUp(String code) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String userId = newUser(null);
            signup.claim(code, userId);
            return userId;
        });
    }

    private void signupClaim(String code, String userId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> signup.claim(code, userId));
    }

    private void changeAccount(String userId, String role, String status) {
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = ?, access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, status, userId);
    }

    private String role(String userId) {
        return jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, userId);
    }

    private void capacity(String trainerId, int maxMembers) {
        PrincipalDetails principal = new PrincipalDetails(users.findById(owner).orElseThrow(), Map.of(), ownerIdentity);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        try {
            memberships.setCapacity(owner, trainerId, maxMembers);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void signedIn(String userId, Runnable action) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()));
        try {
            action.run();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private MockHttpServletResponse issue(String userId, String kind) throws Exception {
        return call(userId, json(post(BASE), "{\"kind\":\"" + kind + "\"}"));
    }

    private String code(String userId, String kind) throws Exception {
        MockHttpServletResponse response = issue(userId, kind);
        assertThat(response.getStatus()).isEqualTo(201);
        return json(response).path("code").asText();
    }

    private String qr(String trainerId) throws Exception {
        MockHttpServletResponse response = call(trainerId, post(QR));
        assertThat(response.getStatus()).isEqualTo(201);
        return json(response).path("code").asText();
    }

    private MockHttpServletResponse preview(String code) throws Exception {
        return call(member, json(post(BASE + "/preview"), "{\"code\":\"" + code + "\"}"));
    }

    private MockHttpServletResponse claim(String userId, String code, String consentVersion) throws Exception {
        return call(userId, json(post(BASE + "/claim"), objectMapper.writeValueAsString(
            consentVersion == null ? Map.of("code", code)
                : Map.of("code", code, "serviceConsentVersion", consentVersion))));
    }

    private MockHttpServletResponse accept(String userId, String id, String consentVersion) throws Exception {
        return call(userId, json(post(BASE + "/{id}/accept", id), objectMapper.writeValueAsString(
            consentVersion == null ? Map.of() : Map.of("serviceConsentVersion", consentVersion))));
    }

    private MockHttpServletResponse revoke(String userId, String id) throws Exception {
        return call(userId, delete(BASE + "/{id}", id));
    }

    private String pendingId(String userId) throws Exception {
        return json(call(userId, get(BASE + "/pending"))).get(0).path("invitationId").asText();
    }

    /** 초대한 사람이 목록에서 보는 상태 */
    private String statusOf(String issuer, String code) throws Exception {
        String id = jdbc.queryForObject(
            "SELECT invitation_id FROM invitations WHERE code_hash = ?", String.class, InvitationCodes.hash(code));
        for (JsonNode listed : json(call(issuer, get(BASE)))) {
            if (listed.path("invitationId").asText().equals(id)) return listed.path("status").asText();
        }
        throw new AssertionError("invitation is not listed");
    }

    private String token(String userId) {
        String identity = owner.equals(userId) ? ownerIdentity : null;
        return tokenProvider.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), identity), null, List.of()), null);
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token(userId)))
            .andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private void assertInvalid(MockHttpServletResponse response) throws Exception {
        assertError(response, 404, "INVITATION_INVALID");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    private void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(status);
        assertThat(json(response).path("code").asText()).isEqualTo(code);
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

    private void purge(String userId) {
        jdbc.update("UPDATE user_profiles SET is_deleted = 1, deleted_at = ? WHERE user_id = ?",
            LocalDateTime.of(2000, 1, 1, 0, 0), userId);
        assertThat(purger.purgeUser(userId, LocalDateTime.of(2100, 1, 1, 0, 0))).containsEntry("user_profiles", 1);
    }

    private String rows(String actorId) {
        return jdbc.queryForList("SELECT * FROM invitations WHERE actor_id = ?", actorId).toString();
    }

    private int count(String table, String column, String value) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
    }

    /** 기존 참여 코드 신청 (V20) */
    private MockHttpServletResponse applyWithJoinCode(String userId, String code) throws Exception {
        return call(userId, json(post(MEMBERS + "/applications"), objectMapper.writeValueAsString(Map.of("code", code))));
    }

    private static List<String> fields(JsonNode object) {
        List<String> fields = new ArrayList<>();
        object.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
