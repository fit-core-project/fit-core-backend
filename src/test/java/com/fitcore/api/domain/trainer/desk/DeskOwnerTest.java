package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.jwt.JwtFilter;

/**
 * account_role 이 ADMIN 인 소유자가 자기 회원의 트레이너로 쓰는 데스크. 데스크의 연결은 TrainerLinks 와 MembershipService 가
 * 정하므로, 소유자의 승인된 연결을 그쪽에서도 활성으로 보아야 통과한다.
 */
@TestPropertySource(properties = {
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + DeskOwnerTest.OWNER_SUBJECT})
class DeskOwnerTest extends DeskTestSupport {
    static final String OWNER_SUBJECT = "synthetic-owner-desk-test";

    private Login owner;
    private String member;
    private String link;

    /** @param socialAccountId 이번 로그인에 쓴 소셜 계정. 예전 토큰이면 null */
    private record Login(String userId, String socialAccountId) {
    }

    @BeforeEach
    void ownerWithOneMember() {
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", OWNER_SUBJECT);
        owner = admin(OWNER_SUBJECT);
        member = user("MEMBER", "지우");
        link = ApprovedLinkFixture.earlierTrainer(jdbc, owner.userId(), member);
    }

    @Test
    void theOwnerWorksWithTheirOwnMembersOnly() throws Exception {
        String unlinked = user("MEMBER", "연결 없는 회원");
        String unapproved = uuid();
        jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch, created_at)"
            + " SELECT ?, t.user_id, m.user_id, t.access_epoch, m.access_epoch, '2026-12-01 00:00:00' FROM user_profiles t"
            + " CROSS JOIN user_profiles m WHERE t.user_id = ? AND m.user_id = ?", unapproved, owner.userId(), unlinked);

        assertThat(memberLinks(owner)).containsExactly(link);
        ok(note(owner, link), 201);
        for (String other : List.of(linkAA, linkBC, unapproved)) {
            refused(note(owner, other), 404, "DESK_NOT_FOUND");
            refused(notes(owner, other), 404, "DESK_NOT_FOUND");
        }
        refused(send(trainerA, get(DESK + "/links/{link}/notes", link), ""), 404, "DESK_NOT_FOUND");
        assertThat(values(overview(trainerA, today, today).path("members"), "linkId"))
            .containsExactlyInAnyOrder(linkAA, linkAB);
        assertThat(count("trainer_links", "member_id", unlinked)).as("새 연결을 만들지 않는다").isOne();
        assertThat(jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class,
            owner.userId())).isEqualTo("ADMIN");
    }

    @Test
    void theOwnerNeedsALoginThatIsStillTheirs() throws Exception {
        ok(note(owner, link), 201);
        Login unknownLogin = new Login(owner.userId(), null);
        refused(as(unknownLogin, get(DESK), ""), 403, "DESK_FORBIDDEN");
        refused(note(unknownLogin, link), 403, "DESK_FORBIDDEN");

        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE provider_id = ?", uuid(), OWNER_SUBJECT);
        refused(as(owner, get(DESK), ""), 403, "DESK_FORBIDDEN");
        refused(note(owner, link), 404, "DESK_NOT_FOUND");
    }

    @Test
    void noOtherAdministratorActsAsATrainer() throws Exception {
        Login delegate = admin(uuid());
        jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, access_epoch,"
                + " created_at) SELECT ?, user_id, 'ADMIN_GRANTED', access_epoch, '2026-12-01 00:00:00'"
                + " FROM user_profiles WHERE user_id = ?", owner.userId(), delegate.userId());

        for (Login other : List.of(admin(uuid()), delegate)) {
            String linked = ApprovedLinkFixture.earlierTrainer(jdbc, other.userId(), user("MEMBER", "회원"));
            refused(as(other, get(DESK), ""), 403, "DESK_FORBIDDEN");
            for (String target : List.of(linked, link, linkAA)) {
                refused(note(other, target), 404, "DESK_NOT_FOUND");
            }
        }
        assertThat(memberLinks(owner)).containsExactly(link);
    }

    @Test
    void aPausedOrEndedMembershipClosesTheDeskForTheOwnerToo() throws Exception {
        jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE link_id = ?", utcNow(), link);
        assertThat(memberLinks(owner)).isEmpty();
        refused(note(owner, link), 404, "DESK_NOT_FOUND");

        jdbc.update("UPDATE trainer_links SET paused_at = NULL WHERE link_id = ?", link);
        assertThat(memberLinks(owner)).containsExactly(link);
        ok(note(owner, link), 201);

        disconnect(member, link);
        assertThat(memberLinks(owner)).isEmpty();
        refused(note(owner, link), 404, "DESK_NOT_FOUND");
    }

    /** 샌드박스 요청은 합성 트레이너의 것이라 소유자의 실제 회원이 없고, 실제 요청에는 합성 회원이 없다. */
    @Test
    void theOwnersMembersAndTheirSandboxStayApart() throws Exception {
        assertThat(as(owner, post("/api/v1/admin/sandbox"), "").getStatus()).isEqualTo(200);

        List<String> synthetic = values(ok(as(owner, get(DESK).header(SandboxFilter.HEADER, "TRAINER"), ""), 200)
            .path("members"), "linkId");
        assertThat(synthetic).isNotEmpty().doesNotContain(link);
        refused(as(owner, get(DESK + "/links/{link}/notes", link).header(SandboxFilter.HEADER, "TRAINER"), ""), 404,
            "DESK_NOT_FOUND");

        assertThat(memberLinks(owner)).containsExactly(link);
        refused(note(owner, synthetic.getFirst()), 404, "DESK_NOT_FOUND");
    }

    // ---- helpers ----

    private Login admin(String subject) {
        String userId = user("ADMIN", "관리자");
        String socialAccountId = uuid();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, userId, subject);
        return new Login(userId, socialAccountId);
    }

    private List<String> memberLinks(Login login) throws Exception {
        return values(ok(as(login, get(DESK), ""), 200).path("members"), "linkId");
    }

    private MockHttpServletResponse notes(Login login, String linkId) throws Exception {
        return as(login, get(DESK + "/links/{link}/notes", linkId), "");
    }

    private MockHttpServletResponse note(Login login, String linkId) throws Exception {
        return as(login, post(DESK + "/links/{link}/notes", linkId),
            "{\"requestId\":\"%s\",\"body\":\"메모\"}".formatted(uuid()));
    }

    /** send 와 달리 이번 로그인의 소셜 계정을 토큰에 싣는다. */
    private MockHttpServletResponse as(Login login, MockHttpServletRequestBuilder request, String body) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(new PrincipalDetails(
            users.findById(login.userId()).orElseThrow(), Map.of(), login.socialAccountId()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }
}
