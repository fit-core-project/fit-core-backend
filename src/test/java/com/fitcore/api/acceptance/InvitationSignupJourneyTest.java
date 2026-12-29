package com.fitcore.api.acceptance;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.TokenProvider;
import com.fitcore.api.global.auth.proof.LoginProofStore;
import com.fitcore.api.infrastructure.mail.TransactionalMail;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Owner invites a trainer, the trainer invites a member, and both join by email. Real security filters, signup, invitation,
 * membership and session beans over Flyway and H2; only the outgoing mail is a mock, behind the provider-neutral interface.
 * Every token comes from the session exchange and is reused as a browser would. Every account and value is made up.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true",
    "app.frontend-url=" + InvitationSignupJourneyTest.FRONTEND,
    "CORS_ALLOWED_ORIGINS=" + InvitationSignupJourneyTest.FRONTEND,
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + InvitationSignupJourneyTest.OWNER_SUBJECT
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
class InvitationSignupJourneyTest {
    static final String FRONTEND = "https://fit.example.test";
    static final String OWNER_SUBJECT = "synthetic-owner-signup-journey";
    private static final String INVITATIONS = "/api/v1/invitations";
    private static final String EMAIL = "/api/v1/auth/email";
    private static final String CONSENTS = "/api/trainer/privacy/consents";
    private static final String MEMBERS = "/api/trainer/members";
    private static final String PASSWORD = "synthetic journey password";
    private static final Pattern MAILED_CODE = Pattern.compile("[2-9A-HJ-NP-Z]{4}-[2-9A-HJ-NP-Z]{4}");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired TokenProvider tokens;
    @Autowired LoginProofStore loginProofs;
    @MockitoBean TransactionalMail mail;

    private final ObjectMapper json = new ObjectMapper();
    private final BlockingQueue<TransactionalMail.Message> outbox = new LinkedBlockingQueue<>();
    /** Keeps the per-client request limits of each test apart. */
    private final String client = UUID.randomUUID().toString();
    private String owner;

    record Invitation(String id, String code) {
    }

    /** A started signup and the code that was mailed for it. */
    record Challenge(String email, String id, String code) {
    }

    record Reply(int status, String text, JsonNode body, MockHttpServletResponse raw) {
        /** "status" or "status error-code". */
        String outcome() {
            return status < 400 ? "" + status : status + " " + body.path("code").asText();
        }

        String field(String name) {
            return body.required(name).asText();
        }
    }

    @BeforeEach
    void deliverMailHereAndSignTheOwnerIn() throws Exception {
        when(mail.configured()).thenReturn(true);
        doAnswer(sent -> outbox.add(sent.getArgument(0))).when(mail).send(any());
        owner = ownerSession();
    }

    @Test
    void theOwnerInvitesATrainerWhoInvitesAMemberAndConsentConnectsThemOnce() throws Exception {
        // Owner -> trainer. Looking at the invitation needs no login and does not use it.
        Invitation forTrainer = issue(owner, "TRAINER");
        for (int i = 0; i < 2; i++) {
            Reply preview = preview(forTrainer.code());
            assertThat(preview.outcome()).isEqualTo("200");
            assertThat(preview.field("kind")).isEqualTo("TRAINER");
            assertThat(preview.field("inviterName")).isEqualTo("Fit Core");
            assertThat(preview.raw().getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        }

        String trainerEmail = newEmail();
        Challenge trainerSignup = startSignup(trainerEmail);
        assertThat(accountsWith(trainerEmail)).isZero();
        Reply trainerCreated = completeSignup(trainerSignup, forTrainer.code());
        assertThat(trainerCreated.outcome()).isEqualTo("201");
        assertThat(roleOf(trainerEmail)).isEqualTo("TRAINER");
        assertThat(statusOf(owner, forTrainer)).isEqualTo("COMPLETED");

        String trainer = exchange(trainerCreated.field("loginCode"));
        assertThat(exchangeReply(trainerCreated.field("loginCode")).outcome()).isEqualTo("409 LOGIN_PROOF_USED");
        assertThat(read("/api/profile/me", trainer).required("email").asText()).isEqualTo(trainerEmail);
        assertThat(read(MEMBERS, trainer)).isEmpty();
        assertCapacity(trainer, 0);

        // Trainer -> member, from a separate email login rather than the one signup opened.
        trainer = login(trainerEmail);
        Invitation forMember = issue(trainer, "MEMBER");
        Reply memberPreview = preview(forMember.code());
        assertThat(memberPreview.outcome()).isEqualTo("200");
        assertThat(memberPreview.field("kind")).isEqualTo("MEMBER");
        assertThat(memberPreview.field("inviterName")).isNotBlank();
        assertThat(memberPreview.text()).doesNotContain(trainerEmail, nameOf(trainerEmail), userId(trainerEmail));

        String memberEmail = newEmail();
        Reply memberCreated = completeSignup(startSignup(memberEmail), forMember.code());
        assertThat(memberCreated.outcome()).isEqualTo("201");
        assertThat(roleOf(memberEmail)).isEqualTo("MEMBER");
        String member = exchange(memberCreated.field("loginCode"));

        // Signing up only holds the invitation for this account. Nobody is connected before the consent.
        assertThat(statusOf(trainer, forMember)).isEqualTo("CLAIMED");
        assertThat(preview(forMember.code()).outcome()).isEqualTo("404 INVITATION_INVALID");
        assertThat(read(MEMBERS, trainer)).isEmpty();
        assertCapacity(trainer, 0);
        JsonNode pending = read(INVITATIONS + "/pending", member);
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).required("invitationId").asText()).isEqualTo(forMember.id());
        assertThat(pending.get(0).required("inviterName")).isEqualTo(memberPreview.body().required("inviterName"));

        assertThat(accept(member, forMember, null).outcome()).isEqualTo("409 TRAINER_SERVICE_CONSENT_REQUIRED");
        JsonNode notice = serviceConsent(member);
        assertThat(notice.required("granted").asBoolean()).isFalse();
        String version = notice.required("version").asText();

        Reply accepted = accept(member, forMember, version);
        assertThat(accepted.outcome()).isEqualTo("200");
        assertThat(accepted.field("result")).isEqualTo("MEMBER_LINKED");
        assertThat(accepted.body().required("reauthenticate").asBoolean()).isFalse();
        JsonNode membership = accepted.body().required("membership");
        assertThat(membership.required("status").asText()).isEqualTo("ACTIVE");
        assertThat(accepted.text()).doesNotContain(trainerEmail, userId(trainerEmail), forMember.code());
        assertThat(serviceConsent(member).required("granted").asBoolean()).isTrue();

        // A lost response is sent again, from this login and from a new one, and changes nothing.
        String secondLogin = login(memberEmail);
        for (Reply replay : List.of(accept(member, forMember, version), accept(member, forMember, null),
            accept(secondLogin, forMember, version))) {
            assertThat(replay.outcome()).isEqualTo("200");
            assertThat(replay.body()).isEqualTo(accepted.body());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consent_audit WHERE user_id = ?",
            Integer.class, userId(memberEmail))).isEqualTo(1);
        assertThat(read(INVITATIONS + "/pending", member)).isEmpty();
        assertThat(statusOf(trainer, forMember)).isEqualTo("COMPLETED");

        // Both sides see the same single relationship.
        JsonNode members = read(MEMBERS, trainer);
        assertThat(members).hasSize(1);
        assertThat(members.get(0).required("status").asText()).isEqualTo("ACTIVE");
        for (JsonNode seen : List.of(members.get(0), relationship(trainer), relationship(member))) {
            assertThat(seen.required("linkId")).isEqualTo(membership.required("linkId"));
        }
        assertCapacity(trainer, 1);
    }

    @Test
    void aRefusedInvitationLeavesNoAccountAndTheMailedCodeStillWorks() throws Exception {
        String trainer = invitedTrainer();
        Invitation used = issue(owner, "TRAINER");
        assertThat(completeSignup(startSignup(newEmail()), used.code()).outcome()).isEqualTo("201");
        Invitation expired = issue(trainer, "MEMBER");
        jdbc.update("UPDATE invitations SET expires_at = ? WHERE invitation_id = ?",
            LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1), expired.id());
        // Both are still good when the visitor opens them and asks for the mail.
        Invitation revokedTrainer = issue(owner, "TRAINER");
        Invitation revokedMember = issue(trainer, "MEMBER");
        assertThat(preview(revokedTrainer.code()).outcome()).isEqualTo("200");
        assertThat(preview(revokedMember.code()).outcome()).isEqualTo("200");
        String email = newEmail();
        Challenge signup = startSignup(email);
        revoke(owner, revokedTrainer);
        revoke(trainer, revokedMember);

        Map<String, Object> before = storedState();
        String proof = proofOf(signup);
        String neverIssued = "A".repeat(43);
        for (String refused : List.of("short", neverIssued, used.code(), expired.code(),
            revokedTrainer.code(), revokedMember.code())) {
            assertThat(preview(refused).outcome()).isEqualTo("404 INVITATION_INVALID");
            Reply reply = completeSignup(signup, refused);
            assertThat(reply.outcome()).isEqualTo("403 INVITATION_INVALID");
            assertThat(reply.text()).doesNotContain(refused, "loginCode");

            assertThat(accountsWith(email)).isZero();
            assertThat(storedState()).isEqualTo(before);
            assertThat(proofOf(signup)).isEqualTo(proof);
            assertThat(send(json(post(EMAIL + "/login"), Map.of("email", email, "password", PASSWORD)), null).outcome())
                .isEqualTo("401 EMAIL_LOGIN_FAILED");
        }

        // The same mailed code finishes the signup with a good invitation, exactly once.
        Invitation good = issue(trainer, "MEMBER");
        Reply created = completeSignup(signup, good.code());
        assertThat(created.outcome()).isEqualTo("201");
        String member = exchange(created.field("loginCode"));
        assertThat(read(INVITATIONS + "/pending", member).findValuesAsText("invitationId"))
            .containsExactly(good.id());
        Invitation spare = issue(trainer, "MEMBER");
        assertThat(completeSignup(signup, spare.code()).outcome()).isEqualTo("400 CODE_INVALID");
        assertThat(statusOf(trainer, spare)).isEqualTo("ACTIVE");
        assertThat(accountsWith(email)).isEqualTo(1);
    }

    @Test
    void anInvitationRevokedAfterSignupKeepsTheAccountButNeverConnectsIt() throws Exception {
        String trainer = invitedTrainer();
        Invitation invitation = issue(trainer, "MEMBER");
        String email = newEmail();
        String member = exchange(completeSignup(startSignup(email), invitation.code()).field("loginCode"));
        String version = serviceConsent(member).required("version").asText();
        String stranger = exchange(completeSignup(startSignup(newEmail()), issue(trainer, "MEMBER").code())
            .field("loginCode"));

        // Only the account that signed up with it can accept it.
        assertThat(accept(stranger, invitation, version).outcome()).isEqualTo("404 INVITATION_NOT_FOUND");
        assertThat(accept(null, invitation, version).status()).isEqualTo(401);
        revoke(trainer, invitation);

        assertThat(read(INVITATIONS + "/pending", member)).isEmpty();
        assertThat(accept(member, invitation, version).outcome()).isEqualTo("404 INVITATION_INVALID");
        assertThat(serviceConsent(member).required("granted").asBoolean()).isFalse();
        assertThat(read(MEMBERS, trainer)).isEmpty();
        assertCapacity(trainer, 0);
        assertThat(read("/api/profile/me", login(email)).required("email").asText()).isEqualTo(email);
    }

    // ---------------------------------------------------------------- invitations

    private Invitation issue(String inviter, String kind) throws Exception {
        Reply issued = send(json(post(INVITATIONS), Map.of("kind", kind)), inviter);
        assertThat(issued.outcome()).isEqualTo("201");
        assertThat(issued.field("url")).isEqualTo(FRONTEND + "/invite#code=" + issued.field("code"));
        return new Invitation(issued.field("invitationId"), issued.field("code"));
    }

    /** Always without a login. */
    private Reply preview(String code) throws Exception {
        return send(json(post(INVITATIONS + "/preview"), Map.of("code", code)), null);
    }

    private void revoke(String inviter, Invitation invitation) throws Exception {
        assertThat(send(delete(INVITATIONS + "/{id}", invitation.id()), inviter).outcome()).isEqualTo("204");
        assertThat(statusOf(inviter, invitation)).isEqualTo("REVOKED");
    }

    private Reply accept(String member, Invitation invitation, String consentVersion) throws Exception {
        return send(json(post(INVITATIONS + "/{id}/accept", invitation.id()),
            consentVersion == null ? Map.of() : Map.of("serviceConsentVersion", consentVersion)), member);
    }

    /** What the inviter sees in their own list. */
    private String statusOf(String inviter, Invitation invitation) throws Exception {
        for (JsonNode listed : read(INVITATIONS, inviter)) {
            if (invitation.id().equals(listed.required("invitationId").asText())) {
                return listed.required("status").asText();
            }
        }
        throw new AssertionError("The invitation is not listed");
    }

    // ---------------------------------------------------------------- signup and login

    private Challenge startSignup(String email) throws Exception {
        Reply started = send(json(post(EMAIL + "/signup/start"), Map.of("email", email)), null);
        assertThat(started.outcome()).isEqualTo("202");
        TransactionalMail.Message sent = outbox.poll(10, TimeUnit.SECONDS);
        assertThat(sent).as("mail").isNotNull();
        assertThat(sent.to()).isEqualTo(email);
        Matcher code = MAILED_CODE.matcher(sent.text());
        assertThat(code.find()).as("a code in the mail").isTrue();
        assertThat(started.text()).doesNotContain(code.group());
        return new Challenge(email, started.field("challengeId"), code.group());
    }

    private Reply completeSignup(Challenge signup, String invitationCode) throws Exception {
        return send(json(post(EMAIL + "/signup/complete"), Map.of("challengeId", signup.id(), "code", signup.code(),
            "password", PASSWORD, "invitationCode", invitationCode, "name", "Private " + signup.email().hashCode())), null);
    }

    /** A trainer who joined with a real owner invitation. */
    private String invitedTrainer() throws Exception {
        Reply created = completeSignup(startSignup(newEmail()), issue(owner, "TRAINER").code());
        assertThat(created.outcome()).isEqualTo("201");
        return exchange(created.field("loginCode"));
    }

    private String login(String email) throws Exception {
        Reply reply = send(json(post(EMAIL + "/login"), Map.of("email", email, "password", PASSWORD)), null);
        assertThat(reply.outcome()).isEqualTo("200");
        return exchange(reply.field("loginCode"));
    }

    private Reply exchangeReply(String loginCode) throws Exception {
        return send(post("/api/v1/auth/session/exchange").header(HttpHeaders.ORIGIN, FRONTEND), loginCode);
    }

    /** @return the access token of a new login session */
    private String exchange(String loginCode) throws Exception {
        Reply reply = exchangeReply(loginCode);
        assertThat(reply.outcome()).isEqualTo("200");
        assertThat(reply.raw().getCookie("__Host-fitcore_session")).isNotNull();
        return reply.field("accessToken");
    }

    /**
     * The owner signs in with Kakao, which would leave this machine. The login code is made as OAuth2SuccessHandler makes it
     * and everything after that is real. A new owner per test keeps the issue limit from adding up.
     */
    private String ownerSession() throws Exception {
        UserProfileEntity user = users.saveAndFlush(
            UserProfileEntity.builder().email(newEmail()).nickname("owner-" + client.substring(0, 8)).build());
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", user.getUserId());
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", OWNER_SUBJECT);
        String socialId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialId, user.getUserId(), OWNER_SUBJECT);
        PrincipalDetails login = new PrincipalDetails(user, Map.of(), socialId);
        return exchange(loginProofs.issue(tokens.createToken(
            new UsernamePasswordAuthenticationToken(login, null, login.getAuthorities()), null)));
    }

    // ---------------------------------------------------------------- what each party sees

    private JsonNode serviceConsent(String member) throws Exception {
        for (JsonNode state : read(CONSENTS, member).required("consents")) {
            if ("SERVICE".equals(state.required("purpose").asText())) {
                return state;
            }
        }
        throw new AssertionError("Missing SERVICE notice");
    }

    private JsonNode relationship(String party) throws Exception {
        JsonNode relationships = read("/api/trainer/relationships", party).required("relationships");
        assertThat(relationships).hasSize(1);
        assertThat(relationships.get(0).required("status").asText()).isEqualTo("ACTIVE");
        return relationships.get(0);
    }

    private void assertCapacity(String trainer, int active) throws Exception {
        JsonNode capacity = read(MEMBERS + "/capacity", trainer);
        assertThat(capacity.required("activeCount").asInt()).isEqualTo(active);
        assertThat(capacity.required("remaining").asInt()).isEqualTo(capacity.required("maxMembers").asInt() - active);
    }

    // ---------------------------------------------------------------- stored rows

    /** Everything a signup writes, apart from the number of tries counted on the mailed code. */
    private Map<String, Object> storedState() {
        return Map.of(
            "users", count("user_profiles"),
            "logins", count("social_accounts"),
            "passwords", count("email_credentials"),
            "capacities", count("trainer_member_capacities"),
            "roleChanges", count("account_audit_logs"),
            "memberships", count("trainer_memberships"),
            "links", count("trainer_links"),
            "invitations", jdbc.queryForList("SELECT * FROM invitations ORDER BY invitation_id"));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    /** The stored mailbox proof. A refused signup must not use it up. Fails when the row is gone. */
    private String proofOf(Challenge signup) {
        return jdbc.queryForObject("SELECT CONCAT(email, ' ', code_hash, ' ', expires_at) FROM email_challenges"
            + " WHERE challenge_id = ?", String.class, signup.id());
    }

    private int accountsWith(String email) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles WHERE email = ?", Integer.class, email);
    }

    private String userId(String email) {
        return column("user_id", email);
    }

    private String nameOf(String email) {
        return column("name", email);
    }

    private String roleOf(String email) {
        return column("account_role", email);
    }

    private String column(String column, String email) {
        return jdbc.queryForObject("SELECT " + column + " FROM user_profiles WHERE email = ?", String.class, email);
    }

    // ---------------------------------------------------------------- requests

    private static String newEmail() {
        return UUID.randomUUID() + "@fitcore.test";
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Map<String, ?> body)
        throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    /** Requires a 200, so that an empty error reply is never taken for an empty list. */
    private JsonNode read(String path, String accessToken) throws Exception {
        Reply reply = send(get(path), accessToken);
        assertThat(reply.outcome()).as(path).isEqualTo("200");
        return reply.body();
    }

    /** @param bearer access token or login code. null sends no credentials at all. */
    private Reply send(MockHttpServletRequestBuilder request, String bearer) throws Exception {
        if (bearer != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        MockHttpServletResponse response =
            mvc.perform(request.header("X-Forwarded-For", client)).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        boolean parsed = text.startsWith("{") || text.startsWith("[");
        return new Reply(response.getStatus(), text, json.readTree(parsed ? text : "{}"), response);
    }
}
