package com.fitcore.api.acceptance;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.global.auth.SandboxFilter;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The verified owner working as a trainer while the role stays ADMIN: only members who connected themselves, only what
 * each of them allowed, and nobody else with an ADMIN role or a delegated permission. Real filters, signed logins and
 * committed H2 rows.
 */
@TestPropertySource(properties = {
    "fit.trainer.help.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.help.planner-enabled=false", "fit.trainer.sharing-sweep-ms=86400000",
    // MariaDB's default. It exposes a check that re-reads a stale snapshot after waiting for a lock.
    "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ"})
class OwnerTrainerTest extends TrainerApprovalSupport {
    private static final String INVITATIONS = "/api/v1/invitations";
    private static final String QR = INVITATIONS + "/application-qr";
    private static final String MODE = "/api/v1/auth/mode";
    private static final String RELATIONSHIPS = "/api/trainer/relationships";
    private static final String MY_CAPACITY = MEMBERS + "/capacity";
    private static final String SHARES = "/api/trainer/shares";
    private static final String CARE = "/api/trainer/care";
    private static final String ASK = "/api/trainer/help/ask";
    private static final String PT = "/api/trainer/pt/links/";
    private static final String CONSENT = ConsentPurpose.SERVICE.version();

    @Autowired JdbcTemplate jdbc;

    /** Every test gets a new owner, so no test sees the members of another. */
    @Override
    Actor registerOperator() {
        jdbc.update("UPDATE user_profiles SET email = CONCAT('former+', user_id) WHERE email = ?",
            H2_SUBJECT + "@fitcore.test");
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", H2_SUBJECT);
        return super.registerOperator();
    }

    // ---------------------------------------------------------------- inviting and connecting

    @Test
    void theOwnerInvitesAMemberWhoIsConnectedOnlyByTheirOwnConsent() throws Exception {
        Map<String, Object> before = account(owner);
        expectNoMembers(owner);
        owner.call(get(MODE)).andExpect(status().isOk()).andExpect(jsonPath("$.accountRole").value("ADMIN"))
            .andExpect(jsonPath("$.owner").value(true)).andExpect(jsonPath("$.access.admin").value(true))
            .andExpect(jsonPath("$.access.trainer").value(true));

        String code = invite(owner);
        member.call(submit(INVITATIONS + "/preview", code(code))).andExpect(status().isOk())
            .andExpect(jsonPath("$.kind").value("MEMBER"));
        member.call(claim(code, null)).andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TRAINER_SERVICE_CONSENT_REQUIRED"));
        expectNoMembers(owner);

        String link = body(member.call(claim(code, CONSENT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.result").value("MEMBER_LINKED")).andExpect(jsonPath("$.reauthenticate").value(false)))
            .required("membership").required("linkId").asText();
        otherMember.call(claim(code, CONSENT)).andExpect(status().isNotFound());

        for (Actor party : List.of(owner, member)) {
            party.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].linkId").value(link));
        }
        owner.call(get(RELATIONSHIPS)).andExpect(jsonPath("$.role").value("TRAINER"))
            .andExpect(jsonPath("$.relationships.length()").value(1));
        expectNoMembers(trainer);
        otherMember.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());

        // The owner's own account and login are exactly what they were, and administration still works.
        assertThat(account(owner)).isEqualTo(before);
        expectRole(owner, "ADMIN").andExpect(jsonPath("$.owner").value(true));
        owner.call(get("/api/admin/audit-logs")).andExpect(status().isOk());
    }

    @Test
    void theQrAndTheParticipationCodeOnlyMakeApplicationsTheOwnerApproves() throws Exception {
        String qr = body(owner.call(post(QR)).andExpect(status().isCreated())).required("code").asText();
        owner.call(get(QR)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(qr));
        String first = body(member.call(claim(qr, CONSENT)).andExpect(status().isOk())
            .andExpect(jsonPath("$.result").value("APPLICATION_PENDING")))
            .required("membership").required("applicationId").asText();
        String second = applyForMembership(owner, otherMember);
        expectNoMembers(owner);

        // Another trainer cannot decide about the owner's applicants, nor the owner about theirs.
        assertThat(approve(trainer, first).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(approve(owner, applyForMembership(trainer, register("applicant", "synthetic-" + UUID.randomUUID())))
            .andReturn().getResponse().getStatus()).isEqualTo(404);

        String link = approveLink(owner, first);
        owner.call(post(MEMBERS + "/{id}/reject", second)).andExpect(status().is2xxSuccessful());
        owner.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].linkId").value(link));
        otherMember.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void theOwnerHasTheCapacityOfANewTrainerUnlessOneIsStored() throws Exception {
        expectCapacity(owner, 10, 0);
        String code = body(owner.call(post(MEMBERS + "/code")).andExpect(status().is2xxSuccessful()))
            .required("code").asText();
        String last = null;
        for (int number = 1; number <= 11; number++) {
            Actor applicant = register("applicant", "synthetic-" + UUID.randomUUID());
            agreeToService(applicant);
            last = body(applicant.call(submit(MEMBERS + "/applications", code(code))).andExpect(status().is2xxSuccessful()))
                .required("applicationId").asText();
            if (number <= 10) approveLink(owner, last);
        }
        expectCapacity(owner, 10, 10);
        approve(owner, last).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TRAINER_CAPACITY_FULL"));
        member.call(claim(invite(owner), CONSENT)).andExpect(status().isConflict());
        expectCapacity(owner, 10, 10);
        assertThat(count("trainer_member_capacities", "trainer_id", owner.id)).as("Reading stores nothing").isZero();

        // A stored capacity wins, in both directions.
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 11, ?)",
            owner.id, LocalDateTime.now());
        approveLink(owner, last);
        expectCapacity(owner, 11, 11);
        jdbc.update("UPDATE trainer_member_capacities SET max_members = 3 WHERE trainer_id = ?", owner.id);
        owner.call(get(MY_CAPACITY)).andExpect(jsonPath("$.maxMembers").value(3))
            .andExpect(jsonPath("$.activeCount").value(11)).andExpect(jsonPath("$.remaining").value(0));
    }

    // ---------------------------------------------------------------- what the owner may see and do

    @Test
    void theOwnerCoachesTheirOwnMemberAndReachesNobodyElses() throws Exception {
        String link = connect(owner, member);
        String foreign = connect(trainer, otherMember);
        agree(otherMember, "SENSITIVE");
        share(otherMember, foreign, "WORKOUT", bench(otherMember, "133.00"));

        // Connected is not enough to see a record. Each one needs the member's consent and their own choice.
        String workout = bench(member, "82.50");
        String meal = meal(member, "shared-meal");
        meal(member, "private-meal");
        assertThat(careMember(link).required("sharing").asBoolean()).isFalse();
        owner.call(ask("최근 3개월 벤치프레스 추이 알려줘", link)).andExpect(status().isNotFound());
        agree(member, "SENSITIVE");
        String sharedWorkout = share(member, link, "WORKOUT", workout);
        String sharedMeal = share(member, link, "DIET", meal);

        JsonNode received = body(owner.call(get(SHARES + "/received/" + link)).andExpect(status().isOk()));
        assertThat(received.findValuesAsText("shareId")).containsExactlyInAnyOrder(sharedWorkout, sharedMeal);
        assertThat(body(owner.call(get(SHARES + "/received/" + link + "/" + sharedWorkout)).andExpect(status().isOk()))
            .toString()).contains("82.5").doesNotContain(member.id, "@");
        JsonNode care = body(owner.call(get(CARE + "/" + link)).andExpect(status().isOk()));
        assertThat(care.required("workouts")).hasSize(1);
        assertThat(care.required("dietDays")).hasSize(1);
        assertThat(care.required("body")).isEmpty();
        assertThat(care.required("targets").isNull()).isTrue();
        assertThat(care.toString()).contains("shared-meal").doesNotContain("private-meal", member.id, "@");
        assertThat(careMember(link).required("sharing").asBoolean()).isTrue();

        // PT, coaching, the trainer helper and a routine.
        JsonNode lesson = body(owner.call(submit(PT + link + "/appointments", appointment()))
            .andExpect(status().isCreated()));
        member.call(submit(PT + link + "/appointments/" + lesson.required("id").asText() + "/accept",
            json.createObjectNode().set("version", lesson.required("version")))).andExpect(status().isOk());
        owner.call(submit(PT + link + "/sessions/grants", json.createObjectNode().put("version", 0)
            .put("requestId", UUID.randomUUID().toString()).put("quantity", 10))).andExpect(status().is2xxSuccessful());
        owner.call(get(PT + link + "/sessions/summary")).andExpect(status().isOk())
            .andExpect(jsonPath("$.remaining").value(10)).andExpect(jsonPath("$.futureConfirmed").value(1));
        owner.call(submit("/api/trainer/coaching/links/" + link + "/shares/" + sharedWorkout + "/comments",
            json.createObjectNode().put("requestId", UUID.randomUUID().toString()).put("body", "good")))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.authorRole").value("TRAINER"));
        assertThat(answer(owner, "다음 주 PT 안 잡힌 회원 알려줘", null)).contains("회원 1명 가운데");
        assertThat(answer(owner, "PT 남은 횟수 알려줘", link)).contains("10회");
        assertThat(answer(owner, "최근 3개월 벤치프레스 추이 알려줘", link)).contains("82.5kg").doesNotContain("133");
        owner.call(get("/api/trainer/help/guides")).andExpect(status().isOk());
        member.call(change("/api/weight/sharing", json.createObjectNode().put("enabled", true).put("trainerId", link)))
            .andExpect(status().isOk());
        owner.call(change("/api/weight/members/" + link + "/prescriptions/47", json.createObjectNode()
            .put("maxWeightKg", 40))).andExpect(status().isOk());
        member.call(get("/api/weight/prescriptions")).andExpect(jsonPath("$[0].maxWeightKg").value(40));
        importRoutine(owner, member, link);

        // Being the owner opens no other trainer's link, and theirs stays closed to every other trainer.
        for (MockHttpServletRequestBuilder call : onLink(foreign)) expectNotFound(owner, call);
        for (MockHttpServletRequestBuilder call : onLink(link)) expectNotFound(trainer, call);
        for (MockHttpServletRequestBuilder call : onLink(link)) expectNotFound(otherMember, call);
        assertThat(body(owner.call(get(CARE))).required("members").findValuesAsText("linkId")).containsExactly(link);
        assertThat(body(trainer.call(get(CARE))).required("members").findValuesAsText("linkId")).containsExactly(foreign);
        // An identifier the owner can look up as an administrator is no way around the link either.
        for (String id : List.of(member.id, otherMember.id)) {
            for (MockHttpServletRequestBuilder call : onLink(id)) expectNotFound(owner, call);
        }
        owner.call(get(WORKOUT, workout)).andExpect(status().isNotFound());

        member.call(delete("/api/trainer/privacy/consents/SENSITIVE")).andExpect(status().isOk());
        assertThat(body(owner.call(get(CARE + "/" + link))).required("workouts")).isEmpty();
        owner.call(ask("최근 3개월 벤치프레스 추이 알려줘", link)).andExpect(status().isNotFound());
        owner.call(get(PT + link + "/sessions/summary")).andExpect(status().isOk());
        member.call(delete("/api/trainer/privacy/consents/SERVICE")).andExpect(status().isOk());
        for (MockHttpServletRequestBuilder call : onLink(link)) expectNotFound(owner, call);
        expectNoMembers(owner);
    }

    @Test
    void eitherSidePausesAndEndsAndTheOwnerSettlesOnlyTheirOwnLessons() throws Exception {
        String link = connect(owner, member);
        String foreign = connect(trainer, otherMember);
        String lesson = endedLesson(link, owner, member);
        String foreignLesson = endedLesson(foreign, trainer, otherMember);

        owner.call(post(RELATIONSHIPS + "/{id}/pause", foreign)).andExpect(status().isNotFound());
        owner.call(post(RELATIONSHIPS + "/{id}/pause", link)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PAUSED"));
        for (MockHttpServletRequestBuilder call : onLink(link)) expectNotFound(owner, call);
        expectCapacity(owner, 10, 0);
        // Only the member can start again.
        ObjectNode resume = json.createObjectNode().put("confirmed", true).put("noticeVersion", CONSENT);
        owner.call(submit(RELATIONSHIPS + "/" + link + "/resume", resume)).andExpect(status().isForbidden());
        member.call(submit(RELATIONSHIPS + "/" + link + "/resume", resume)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ACTIVE"));
        expectCapacity(owner, 10, 1);

        owner.call(post(RELATIONSHIPS + "/{id}/end", link)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ENDED"));
        otherMember.call(delete(LINKS + "/" + foreign)).andExpect(status().isNoContent());
        expectNoMembers(owner);
        assertThat(body(owner.call(get(LINKS + "/pt-settlements")).andExpect(status().isOk())).required("items")
            .findValuesAsText("linkId")).containsExactly(link);
        expectNotFound(owner, get(LINKS + "/" + foreign + "/pt-settlement"));
        expectNotFound(owner, settle(foreign, foreignLesson));
        expectNotFound(trainer, settle(link, lesson));
        owner.call(settle(link, lesson)).andExpect(status().isOk()).andExpect(jsonPath("$.completed").value(1));
        trainer.call(settle(foreign, foreignLesson)).andExpect(status().isOk());
    }

    // ---------------------------------------------------------------- who is not a trainer

    @Test
    void noOtherAdministratorOperatorOrResearcherIsATrainer() throws Exception {
        String link = connect(owner, member);
        // A former trainer whom the owner made an administrator loses the members they had.
        connect(otherTrainer, otherMember);
        Actor delegate = grantAdmin(otherTrainer);
        Actor plainDelegate = grantAdmin(newAccount());
        Actor forged = newAccount();
        jdbc.update("UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?", forged.id);
        Actor operator = newAccount();
        Actor researcher = newAccount();
        delegate(operator, "OPERATOR");
        delegate(researcher, "RESEARCHER");

        for (Actor admin : List.of(delegate, plainDelegate)) {
            expectRole(admin, "ADMIN").andExpect(jsonPath("$.owner").value(false));
            admin.call(get("/api/admin/audit-logs")).andExpect(status().isOk());
        }
        otherMember.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
        long invitations = count("invitations");
        for (Actor other : List.of(delegate, plainDelegate, forged, operator, researcher)) {
            other.call(get(MODE)).andExpect(status().isOk()).andExpect(jsonPath("$.access.trainer").value(false));
            for (String kind : List.of("MEMBER", "TRAINER")) {
                other.call(submit(INVITATIONS, json.createObjectNode().put("kind", kind))).andExpect(status().isForbidden());
            }
            for (MockHttpServletRequestBuilder call : List.of(get(QR), post(QR), post(MEMBERS + "/code"), get(MY_CAPACITY),
                get(INVITES), get(CARE), get("/api/trainer/help/guides"), ask("다음 주 PT 안 잡힌 회원 알려줘", null))) {
                other.call(call).andExpect(status().isForbidden());
            }
            for (MockHttpServletRequestBuilder call : onLink(link)) {
                assertThat(other.call(call).andReturn().getResponse().getStatus()).isIn(403, 404);
            }
        }
        assertThat(count("invitations")).isEqualTo(invitations);
        assertThat(count("trainer_member_codes", "trainer_id", delegate.id)).as("No new code").isLessThanOrEqualTo(1);
        // The owner is unaffected by any of them.
        owner.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1));
    }

    /** The identity decides at every request. A login the server cannot tie to a social account is not the owner's. */
    @Test
    void theOwnersAccessFollowsTheConfiguredIdentityAndItsLogin() throws Exception {
        String link = connect(owner, member);
        String code = invite(owner);
        String social = socialAccounts.findByUserUserId(owner.id).getFirst().getId();
        Actor unverified = new Actor(users.findById(owner.id).orElseThrow(), null);
        expectNotATrainer(unverified, link);
        owner.call(get(MY_CAPACITY)).andExpect(status().isOk());
        member.call(get(LINKS)).andExpect(jsonPath("$[0].linkId").value(link));

        List<List<String>> outages = List.of(
            List.of("UPDATE user_profiles SET status = 'BANNED' WHERE user_id = ?",
                "UPDATE user_profiles SET status = 'ACTIVE' WHERE user_id = ?"),
            List.of("UPDATE user_profiles SET account_role = 'MEMBER' WHERE user_id = ?",
                "UPDATE user_profiles SET account_role = 'ADMIN' WHERE user_id = ?"),
            List.of("UPDATE social_accounts SET provider_id = UPPER(provider_id) WHERE user_id = ?",
                "UPDATE social_accounts SET provider_id = LOWER(provider_id) WHERE user_id = ?"),
            List.of("UPDATE social_accounts SET provider = 'google' WHERE user_id = ?",
                "UPDATE social_accounts SET provider = 'kakao' WHERE user_id = ?"));
        for (List<String> outage : outages) {
            jdbc.update(outage.get(0), owner.id);
            expectNotATrainer(owner, link);
            member.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
            otherMember.call(claim(code, CONSENT)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVITATION_INVALID"));
            jdbc.update(outage.get(1), owner.id);
            member.call(get(LINKS)).andExpect(jsonPath("$[0].linkId").value(link));
        }

        // The configured identity now belongs to somebody else: neither account keeps or inherits the member.
        jdbc.update("DELETE FROM social_accounts WHERE id = ?", social);
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", H2_SUBJECT, trainer.id);
        Actor next = signInAsOwner(trainer);
        assertThat(jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class, owner.id))
            .isEqualTo("MEMBER");
        member.call(get(LINKS)).andExpect(jsonPath("$").isEmpty());
        expectNoMembers(next);
        otherMember.call(claim(code, CONSENT)).andExpect(status().isNotFound());
    }

    /** Becoming the owner connects nobody, brings back no earlier member and changes no stored capacity. */
    @Test
    void aTrainerWhoBecomesTheOwnerStartsWithoutTheirEarlierMembers() throws Exception {
        String earlier = connect(trainer, member);
        String code = invite(trainer);
        jdbc.update("UPDATE trainer_member_capacities SET max_members = 4 WHERE trainer_id = ?", trainer.id);
        long links = count("trainer_links");
        long applications = count("trainer_memberships");
        jdbc.update("DELETE FROM social_accounts WHERE provider = 'kakao' AND provider_id = ?", H2_SUBJECT);
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", H2_SUBJECT, trainer.id);

        Actor promoted = signInAsOwner(trainer);

        expectRole(promoted, "ADMIN").andExpect(jsonPath("$.owner").value(true));
        expectNoMembers(promoted);
        expectCapacity(promoted, 4, 0);
        for (MockHttpServletRequestBuilder call : onLink(earlier)) expectNotFound(promoted, call);
        otherMember.call(claim(code, CONSENT)).andExpect(status().isNotFound());
        assertThat(count("trainer_links")).isEqualTo(links);
        assertThat(count("trainer_memberships")).isEqualTo(applications);

        // The same person connects again only by applying again.
        String link = connect(promoted, member);
        assertThat(link).isNotEqualTo(earlier);
        promoted.call(get(LINKS)).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].linkId").value(link));
    }

    /** The eleven synthetic accounts stay with their own synthetic trainer. */
    @Test
    void theOwnersOwnLinksAndTheirSandboxNeverMix() throws Exception {
        String sandbox = "/api/v1/admin/sandbox";
        owner.call(post(sandbox)).andExpect(status().isOk()).andExpect(jsonPath("$.ready").value(true));
        String synthetic = "SELECT COUNT(*) FROM user_profiles WHERE sandbox_owner_id = ?";
        assertThat(jdbc.queryForObject(synthetic, Integer.class, owner.id)).isEqualTo(11);
        String code = body(owner.call(post(MEMBERS + "/code")).andExpect(status().is2xxSuccessful()))
            .required("code").asText();

        assertThat(owner.call(claim(invite(owner), CONSENT).header(SandboxFilter.HEADER, "MEMBER_1"))
            .andReturn().getResponse().getStatus()).isBetween(400, 499);
        assertThat(owner.call(submit(MEMBERS + "/applications", code(code)).header(SandboxFilter.HEADER, "MEMBER_1"))
            .andReturn().getResponse().getStatus()).isBetween(400, 499);
        expectNoMembers(owner);
        String link = connect(owner, member);

        assertThat(count("trainer_links", "trainer_id", owner.id)).isEqualTo(1);
        JsonNode syntheticLinks = body(owner.call(get(LINKS).header(SandboxFilter.HEADER, "TRAINER"))
            .andExpect(status().isOk()));
        assertThat(syntheticLinks.findValuesAsText("linkId")).hasSize(10).doesNotContain(link);
        for (JsonNode row : syntheticLinks) {
            for (MockHttpServletRequestBuilder call : onLink(row.required("linkId").asText())) expectNotFound(owner, call);
        }
        assertThat(jdbc.queryForObject(synthetic, Integer.class, owner.id)).isEqualTo(11);
    }

    // ---------------------------------------------------------------- helpers

    /** Everything a trainer reads or writes through one link. Built anew because a request is used once. */
    private List<MockHttpServletRequestBuilder> onLink(String link) {
        return List.of(get(SHARES + "/received/" + link), get(CARE + "/" + link),
            get("/api/trainer/coaching/links/" + link + "/schedules"),
            get("/api/trainer/coaching/links/" + link + "/threads"), get(PT + link + "/sessions/summary"),
            get(PT + link + "/appointments").param("from", today().toString()).param("to", today().plusDays(7).toString()),
            submit(PT + link + "/appointments", appointment()), ask("PT 남은 횟수 알려줘", link),
            get("/api/weight/members/" + link + "/prescriptions"));
    }

    private void expectNotFound(Actor actor, MockHttpServletRequestBuilder call) throws Exception {
        var answer = actor.call(call).andReturn();
        // A member is refused before the link is looked at on the routes that only a trainer has.
        List<Integer> refused = actor == otherMember ? List.of(403, 404) : List.of(404);
        assertThat(answer.getResponse().getStatus()).as(answer.getRequest().getMethod() + " "
            + answer.getRequest().getRequestURI()).isIn(refused);
    }

    private void expectNotATrainer(Actor actor, String link) throws Exception {
        for (MockHttpServletRequestBuilder call : List.of(get(MY_CAPACITY), get(CARE), post(QR), get(CARE + "/" + link),
            submit(INVITATIONS, json.createObjectNode().put("kind", "MEMBER")), get(PT + link + "/sessions/summary"),
            get(SHARES + "/received/" + link))) {
            var answer = actor.call(call).andReturn();
            assertThat(answer.getResponse().getStatus()).as(answer.getRequest().getRequestURI()).isIn(401, 403, 404);
        }
    }

    private void expectNoMembers(Actor coach) throws Exception {
        coach.call(get(LINKS)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        coach.call(get(MY_CAPACITY)).andExpect(status().isOk()).andExpect(jsonPath("$.activeCount").value(0));
    }

    private void expectCapacity(Actor coach, int max, int active) throws Exception {
        coach.call(get(MY_CAPACITY)).andExpect(status().isOk()).andExpect(jsonPath("$.maxMembers").value(max))
            .andExpect(jsonPath("$.activeCount").value(active)).andExpect(jsonPath("$.remaining").value(max - active));
    }

    private JsonNode careMember(String link) throws Exception {
        JsonNode members = body(owner.call(get(CARE)).andExpect(status().isOk())).required("members");
        assertThat(members.findValuesAsText("linkId")).containsExactly(link);
        return members.required(0);
    }

    private Actor newAccount() {
        return register("account", "synthetic-" + UUID.randomUUID());
    }

    /** A real delegation by the owner, and the account signed in again. */
    private Actor grantAdmin(Actor account) throws Exception {
        owner.call(submit("/api/admin/accounts/" + account.id + "/role", json.createObjectNode().put("role", "ADMIN")))
            .andExpect(status().isNoContent());
        return signIn(account);
    }

    private void delegate(Actor account, String type) {
        jdbc.update("INSERT INTO delegation_grants (grant_id, user_id, grant_type, granted_by, access_epoch, granted_at)"
            + " SELECT ?, user_id, ?, ?, access_epoch, ? FROM user_profiles WHERE user_id = ?",
            UUID.randomUUID().toString(), type, owner.id, LocalDateTime.now(), account.id);
    }

    private Actor signIn(Actor account) {
        return new Actor(users.findById(account.id).orElseThrow(),
            socialAccounts.findByUserUserId(account.id).getFirst().getId());
    }

    private Actor signInAsOwner(Actor account) {
        bootstrap.onVerifiedLogin(socialAccounts.findByProviderAndProviderId("kakao", H2_SUBJECT).orElseThrow());
        return signIn(account);
    }

    private String invite(Actor coach) throws Exception {
        return body(coach.call(submit(INVITATIONS, json.createObjectNode().put("kind", "MEMBER")))
            .andExpect(status().isCreated())).required("code").asText();
    }

    private ObjectNode code(String code) {
        return json.createObjectNode().put("code", code);
    }

    private MockHttpServletRequestBuilder claim(String code, String consentVersion) {
        return submit(INVITATIONS + "/claim", code(code).put("serviceConsentVersion", consentVersion));
    }

    private MockHttpServletRequestBuilder ask(String question, String linkId) {
        return submit(ASK, json.createObjectNode().put("question", question).put("linkId", linkId));
    }

    private String answer(Actor coach, String question, String linkId) throws Exception {
        return body(coach.call(ask(question, linkId)).andExpect(status().isOk())).toString();
    }

    private ObjectNode appointment() {
        return json.createObjectNode().put("date", today().plusDays(7).toString()).put("startTime", "10:00")
            .put("endTime", "11:00");
    }

    private void importRoutine(Actor coach, Actor member, String link) throws Exception {
        JsonNode invite = body(coach.call(submit(INVITES, json.createObjectNode().put("routineFinalId", saveRoutine(coach))))
            .andExpect(status().is2xxSuccessful()));
        member.call(submit(INVITES + "/preview", code(invite.required("code").asText()))).andExpect(status().isOk());
        member.call(submit(INVITES + "/accept", code(invite.required("code").asText()).put("confirmed", true)
            .put("inviteId", invite.required("inviteId").asText()))).andExpect(status().is2xxSuccessful())
            .andExpect(jsonPath("$.linkId").value(link)).andExpect(jsonPath("$.routine.userId").value(member.id));
    }

    private void agree(Actor actor, String purpose) throws Exception {
        actor.call(change("/api/trainer/privacy/consents/" + purpose, json.createObjectNode().put("confirmed", true)
            .put("version", ConsentPurpose.valueOf(purpose).version()))).andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder change(String url, ObjectNode content) {
        return put(url).contentType(MediaType.APPLICATION_JSON).content(content.toString());
    }

    /** A completed bench press today, recorded but not shared. */
    private String bench(Actor lifter, String weight) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workout_sessions (workout_session_id, user_id, workout_date, split_label, duration_min,"
            + " session_note) VALUES (?, ?, ?, ?, 45, ?)", id, lifter.id, today(), PRIVATE_NOTE, PRIVATE_NOTE);
        jdbc.update("INSERT INTO workout_sets (workout_set_id, workout_session_id, exercise_order, exercise_id,"
            + " exercise_name_snapshot, set_index, set_type, weight_kg, reps, rest_sec, set_note)"
            + " VALUES (RANDOM_UUID(), ?, 1, '30', ?, 1, 'working', ?, 5, 90, ?)", id, PRIVATE_NOTE,
            new java.math.BigDecimal(weight), PRIVATE_NOTE);
        return id;
    }

    private String meal(Actor actor, String food) throws Exception {
        actor.call(post("/api/diet-logs").contentType(MediaType.APPLICATION_JSON).content(json.createArrayNode()
            .add(json.createObjectNode().put("logDate", today().toString()).put("foodName", food).put("kcal", 100)
                .put("source", "manual")).toString())).andExpect(status().isCreated());
        return jdbc.queryForObject("SELECT id FROM diet_logs WHERE user_id = ? AND food_name = ?", String.class,
            actor.id, food);
    }

    /** The member's own consent, preview and approval of this one item. */
    private String share(Actor sharer, String link, String type, String itemId) throws Exception {
        String consent = SHARES + "/links/" + link + "/consent";
        JsonNode notice = body(sharer.call(get(consent)).andExpect(status().isOk()));
        ObjectNode agreed = json.createObjectNode().put("confirmed", true);
        agreed.set("noticeVersion", notice.required("noticeVersion"));
        sharer.call(change(consent, agreed)).andExpect(status().isOk());
        ObjectNode item = json.createObjectNode().put("linkId", link).put("itemType", type).put("itemId", itemId);
        JsonNode preview = body(sharer.call(submit(SHARES + "/preview", item)).andExpect(status().isOk()));
        item.setAll(agreed);
        item.set("previewHash", preview.required("previewHash"));
        ResultActions created = sharer.call(submit(SHARES, item)).andExpect(status().isOk());
        return body(created).required("shareId").asText();
    }

    /** The calendar takes only future lessons, so a finished one is stored directly. */
    private String endedLesson(String link, Actor lessonTrainer, Actor lessonMember) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                + " appointment_date, start_time, end_time, status, version, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', 2, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            id, link, lessonTrainer.id, lessonMember.id, today().minusDays(1), LocalTime.of(10, 0), LocalTime.of(11, 0));
        return id;
    }

    private MockHttpServletRequestBuilder settle(String link, String lesson) {
        return submit(LINKS + "/" + link + "/pt-settlement/lessons/" + lesson + "/outcome", json.createObjectNode()
            .put("version", 0).put("requestId", UUID.randomUUID().toString()).put("appointmentVersion", 2)
            .put("outcome", "COMPLETED"));
    }

    private Map<String, Object> account(Actor actor) {
        return jdbc.queryForMap("SELECT role, account_role, status, access_epoch, min_token_epoch FROM user_profiles"
            + " WHERE user_id = ?", actor.id);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private long count(String table, String column, String value) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", Long.class, value);
    }
}
