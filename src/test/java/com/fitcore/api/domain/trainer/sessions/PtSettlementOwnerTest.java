package com.fitcore.api.domain.trainer.sessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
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
import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.account.OperatorGuard;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.SandboxFilter;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * account_role 이 ADMIN 인 소유자가 자기 회원의 트레이너로서 하는 정산. 모두 합성 자료다.
 *
 * <p>연결은 승인 기록까지 직접 넣는다. 그래서 누가 트레이너인지는 TrainerAccess.activeTrainer 에만 달려 있다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000",
    "app.trainer.master.enabled=true",
    "app.trainer.master.provider=kakao",
    "app.trainer.master.subject=" + PtSettlementOwnerTest.OWNER_SUBJECT})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtSettlementOwnerTest {
    static final String OWNER_SUBJECT = "synthetic-owner-settlement-test";
    private static final String LINKS = "/api/trainer/links/";
    private static final String LIST = LINKS + "pt-settlements";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private PrivacyConsentService privacy;
    @MockitoBean
    private OperatorGuard operatorGuard;

    private final ObjectMapper json = new ObjectMapper();

    private Login owner;
    private Login member;
    private Login trainer;
    /** 소유자와 member 의 끝난 연결 */
    private Stopped own;
    /** 다른 트레이너와 그 회원의 끝난 연결 */
    private Stopped foreign;

    private record Login(String userId, String token) {
    }

    private record Stopped(String link, String lesson) {
    }

    @BeforeEach
    void people() {
        jdbc.update("DELETE FROM social_accounts WHERE provider_id = ?", OWNER_SUBJECT);
        owner = login("ADMIN", OWNER_SUBJECT);
        member = member();
        trainer = login("TRAINER", uuid());
        own = stopped(owner, member);
        foreign = stopped(trainer, member());
    }

    @Test
    void theOwnerSettlesTheirOwnMembersAndNobodyElses() throws Exception {
        assertThat(listed(owner)).containsExactly(own.link());
        JsonNode open = ok(call(owner, get(settlement(own.link()))));
        assertThat(open).isEqualTo(ok(call(member, get(settlement(own.link())))));
        assertThat(open.path("unprocessedCount").asInt()).isOne();

        closed(owner, foreign);
        assertThat(call(trainer, settle(own)).getStatus()).isEqualTo(404);
        assertThat(call(member, settle(own)).getStatus()).isEqualTo(403);

        assertThat(ok(call(owner, settle(own))).path("completed").asInt()).isOne();
        assertThat(events(own)).isOne();
        assertThat(events(foreign)).isZero();
        assertThat(jdbc.queryForObject("SELECT account_role FROM user_profiles WHERE user_id = ?", String.class,
            owner.userId())).isEqualTo("ADMIN");
    }

    /** 어느 소셜 로그인인지 모르는 토큰은 소유자로 치지 않는다. 회원과 보통 트레이너의 예전 토큰은 전과 같다. */
    @Test
    void theOwnerNeedsALoginThatIsStillTheirs() throws Exception {
        ok(call(owner, get(settlement(own.link()))));
        closed(withoutSocialLogin(owner), own);
        ok(call(member, get(settlement(own.link()))));
        ok(call(withoutSocialLogin(trainer), get(settlement(foreign.link()))));

        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE provider_id = ?", uuid(), OWNER_SUBJECT);
        closed(owner, own);
        assertThat(call(member, get(settlement(own.link()))).getStatus()).isEqualTo(404);
        assertThat(events(own)).isZero();
    }

    /** ADMIN 역할, 소유자의 위임, 운영자 권한은 어느 것도 트레이너를 겸하게 하지 않는다. */
    @Test
    void noOtherAdministratorActsAsATrainer() throws Exception {
        when(operatorGuard.allowed(anyString())).thenReturn(true);
        Login delegate = login("ADMIN", uuid());
        jdbc.update("INSERT INTO account_audit_logs (actor_user_id, target_user_id, audit_action, access_epoch,"
                + " created_at) VALUES (?, ?, 'ADMIN_GRANTED', 0, ?)",
            owner.userId(), delegate.userId(), utcNow());

        for (Login admin : List.of(login("ADMIN", uuid()), delegate)) {
            closed(admin, stopped(admin, member()));
            closed(admin, own);
            closed(admin, foreign);
        }
        ok(call(owner, get(settlement(own.link()))));
    }

    @Test
    void onlyAnApprovedStoppedLinkWithConsentIsOpen() throws Exception {
        // 승인 기록이 없는 연결은 소유자라고 해서 이어지지 않는다.
        Stopped unapproved = stopped(owner, member());
        jdbc.update("DELETE FROM trainer_memberships WHERE link_id = ?", unapproved.link());
        closed(owner, unapproved);
        assertThat(listed(owner)).containsExactly(own.link());

        jdbc.update("UPDATE trainer_links SET revoked_at = NULL, active_marker = 1 WHERE link_id = ?", own.link());
        assertThat(call(owner, get(settlement(own.link()))).getStatus()).as("멈추지 않은 연결").isEqualTo(409);
        assertThat(call(owner, settle(own)).getStatus()).isEqualTo(409);
        assertThat(listed(owner)).isEmpty();

        jdbc.update("UPDATE trainer_links SET paused_at = ? WHERE link_id = ?", utcNow(), own.link());
        assertThat(ok(call(owner, get(settlement(own.link())))).path("state").asText()).isEqualTo("PAUSED");

        privacy.withdraw(member.userId(), ConsentPurpose.SERVICE);
        closed(owner, own);
        assertThat(events(own)).isZero();
    }

    /** 같은 토큰이라도 샌드박스 요청에서는 소유자의 실제 회원이 보이지 않고, 실제 요청에서는 합성 연결이 보이지 않는다. */
    @Test
    void theOwnersMembersAndTheirSandboxStayApart() throws Exception {
        assertThat(call(owner, post("/api/v1/admin/sandbox")).getStatus()).isEqualTo(200);
        String synthetic = jdbc.queryForList("SELECT l.link_id FROM trainer_links l"
            + " JOIN user_profiles t ON t.user_id = l.trainer_id WHERE t.sandbox_owner_id = ? ORDER BY l.link_id",
            String.class, owner.userId()).getFirst();
        stop(synthetic);

        for (String persona : List.of("TRAINER", "MEMBER_1")) {
            for (MockHttpServletRequestBuilder request : List.of(get(settlement(own.link())), settle(own))) {
                assertThat(call(owner, request.header(SandboxFilter.HEADER, persona)).getStatus()).isEqualTo(404);
            }
            assertThat(ok(call(owner, get(LIST).header(SandboxFilter.HEADER, persona))).toString())
                .doesNotContain(own.link());
        }
        assertThat(call(owner, get(settlement(synthetic))).getStatus()).isEqualTo(404);
        assertThat(listed(owner)).containsExactly(own.link());
        assertThat(events(own)).isZero();
    }

    // ---- 요청 ----

    /** 없는 연결과 똑같이 답하고 목록에도 없으며 아무것도 기록하지 않는다. */
    private void closed(Login login, Stopped stopped) throws Exception {
        int before = events(stopped);
        for (MockHttpServletRequestBuilder request : List.of(get(settlement(stopped.link())),
            get(settlement(stopped.link()) + "/lessons"), settle(stopped))) {
            assertThat(call(login, request).getStatus()).isEqualTo(404);
        }
        assertThat(listed(login)).doesNotContain(stopped.link());
        assertThat(events(stopped)).isEqualTo(before);
    }

    private List<String> listed(Login login) throws Exception {
        List<String> links = new ArrayList<>();
        ok(call(login, get(LIST))).path("items").forEach(item -> links.add(item.path("linkId").asText()));
        return links;
    }

    private static String settlement(String linkId) {
        return LINKS + linkId + "/pt-settlement";
    }

    private static MockHttpServletRequestBuilder settle(Stopped stopped) {
        return post(settlement(stopped.link()) + "/lessons/" + stopped.lesson() + "/outcome").content(
            "{\"version\":0,\"requestId\":\"%s\",\"appointmentVersion\":2,\"outcome\":\"COMPLETED\"}".formatted(uuid()));
    }

    private MockHttpServletResponse call(Login login, MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + login.token())).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return json.readTree(body);
    }

    private int events(Stopped stopped) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?", Integer.class,
            stopped.link());
    }

    // ---- 준비 ----

    private Login login(String role, String subject) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        String socialAccountId = uuid();
        jdbc.update("INSERT INTO social_accounts (id, user_id, provider, provider_id) VALUES (?, ?, 'kakao', ?)",
            socialAccountId, userId, subject);
        return new Login(userId, token(userId, socialAccountId));
    }

    private Login withoutSocialLogin(Login login) {
        return new Login(login.userId(), token(login.userId(), null));
    }

    private String token(String userId, String socialAccountId) {
        return tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow(), Map.of(), socialAccountId), null, List.of()), null);
    }

    private Login member() {
        Login login = login("MEMBER", uuid());
        privacy.grant(login.userId(), ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        return login;
    }

    /** 승인된 연결에서 어제 끝난 확정 수업 하나를 남기고 지금 끝낸다. 승인은 회원의 동의보다 뒤여야 한다. */
    private Stopped stopped(Login coach, Login coached) {
        String link = ApprovedLinkFixture.earlierTrainer(jdbc, coach.userId(), coached.userId());
        jdbc.update("UPDATE trainer_memberships SET approved_at = ? WHERE link_id = ?", utcNow(), link);
        String lesson = uuid();
        jdbc.update("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                + " appointment_date, start_time, end_time, status, version, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'CONFIRMED', 2, ?, ?)",
            lesson, link, coach.userId(), coached.userId(), LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(1),
            LocalTime.of(10, 0), LocalTime.of(11, 0), utcNow(), utcNow());
        stop(link);
        return new Stopped(link, lesson);
    }

    private void stop(String link) {
        assertThat(jdbc.update("UPDATE trainer_links SET revoked_at = ?, active_marker = NULL WHERE link_id = ?",
            utcNow(), link)).isOne();
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
