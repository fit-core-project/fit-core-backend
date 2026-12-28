package com.fitcore.api.domain.trainer.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** 끝난 신청이 트레이너에게 회원의 지금 별칭을 계속 보여 주지 않는지 공개 API 로 확인한다. 모두 합성 자료다. */
@SpringBootTest(properties = "fit.trainer.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EndedMembershipAliasIntegrationTest {
    private static final String BASE = "/api/trainer/members";
    private static final String BEFORE = "예전별칭";
    private static final String AFTER = "바뀐별칭";
    private static final String COACH = "코치별칭";

    enum Ending {
        REJECTED(MembershipStatus.REJECTED, false),
        CANCELED(MembershipStatus.CANCELED, false),
        WITHDRAWN_WHILE_PENDING(MembershipStatus.CANCELED, false),
        WITHDRAWN_WHILE_ACTIVE(MembershipStatus.RELEASED, true),
        DISCONNECTED(MembershipStatus.RELEASED, true),
        SUSPENDED(MembershipStatus.RELEASED, true);

        private final MembershipStatus shown;
        private final boolean approvedFirst;

        Ending(MembershipStatus shown, boolean approvedFirst) {
            this.shown = shown;
            this.approvedFirst = approvedFirst;
        }
    }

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

    private final ObjectMapper json = new ObjectMapper();
    private String trainer;
    private String member;

    @BeforeEach
    void setUp() {
        trainer = user("TRAINER", COACH);
        member = user("MEMBER", BEFORE);
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 3, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    void anEndedApplicationNeverShowsTheMembersCurrentNicknameToTheTrainer(Ending ending) throws Exception {
        String applicationId = apply();
        String linkId = ending.approvedFirst
            ? ok(call(trainer, post(BASE + "/{id}/approve", applicationId))).path("linkId").asText() : null;
        assertThat(seenByTrainer(applicationId).path("partnerAlias").asText()).isEqualTo(BEFORE);

        end(ending, applicationId, linkId);
        for (String nickname : List.of(BEFORE, AFTER)) {
            jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", nickname, member);
            assertThat(text(call(trainer, get(BASE)))).doesNotContain(BEFORE, AFTER);
        }

        // 행과 끝난 상태는 그대로 남는다.
        JsonNode ended = seenByTrainer(applicationId);
        assertThat(ended.path("status").asText()).isEqualTo(ending.shown.name());
        assertThat(ended.path("partnerAlias").asText()).isEqualTo("회원");
        assertThat(ended.path("linkId").isNull()).isTrue();
        if (ending != Ending.SUSPENDED) {
            // 회원 본인의 신청 내역에서는 어느 트레이너였는지 계속 알 수 있다.
            assertThat(ok(call(member, get(BASE + "/applications"))).get(0).path("partnerAlias").asText())
                .isEqualTo(COACH);
        }
    }

    @Test
    void applyingAgainShowsTheNicknameOnTheNewApplicationOnly() throws Exception {
        String rejected = apply();
        end(Ending.REJECTED, rejected, null);
        jdbc.update("UPDATE user_profiles SET nickname = ? WHERE user_id = ?", AFTER, member);

        String reopened = apply();

        assertThat(reopened).isNotEqualTo(rejected);
        assertThat(seenByTrainer(reopened).path("partnerAlias").asText()).isEqualTo(AFTER);
        assertThat(seenByTrainer(rejected).path("partnerAlias").asText()).isEqualTo("회원");
    }

    // ---------------------------------------------------------------- helpers

    private void end(Ending ending, String applicationId, String linkId) throws Exception {
        switch (ending) {
            case REJECTED -> {
                // 거절 응답과 재요청 응답도 목록과 같은 별칭을 준다.
                for (int i = 0; i < 2; i++) {
                    JsonNode rejected = ok(call(trainer, post(BASE + "/{id}/reject", applicationId)));
                    assertThat(rejected.path("partnerAlias").asText()).isEqualTo("회원");
                }
            }
            case CANCELED -> assertThat(call(member, delete(BASE + "/applications/{id}", applicationId)).getStatus())
                .isEqualTo(204);
            case WITHDRAWN_WHILE_PENDING, WITHDRAWN_WHILE_ACTIVE ->
                ok(call(member, delete("/api/trainer/privacy/consents/SERVICE")));
            case DISCONNECTED -> assertThat(call(member, delete("/api/trainer/links/{id}", linkId)).getStatus())
                .isEqualTo(204);
            case SUSPENDED -> jdbc.update("UPDATE user_profiles SET status = 'BANNED', access_epoch = access_epoch + 1"
                + " WHERE user_id = ?", member);
        }
    }

    private String apply() throws Exception {
        String code = ok(call(trainer, post(BASE + "/code"))).path("code").asText();
        JsonNode application = ok(call(member, post(BASE + "/applications").contentType(MediaType.APPLICATION_JSON)
            .content("{\"code\":\"%s\"}".formatted(code))));
        assertThat(application.path("status").asText()).isEqualTo("PENDING");
        return application.path("applicationId").asText();
    }

    private JsonNode seenByTrainer(String applicationId) throws Exception {
        for (JsonNode listed : ok(call(trainer, get(BASE)))) {
            if (listed.path("applicationId").asText().equals(applicationId)) return listed;
        }
        throw new AssertionError("application is not listed");
    }

    private String user(String role, String nickname) {
        String userId = users.saveAndFlush(UserProfileEntity.builder()
            .email(UUID.randomUUID() + "@fitcore.test").nickname(nickname).status(UserStatus.ACTIVE).build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ? WHERE user_id = ?", role, userId);
        return userId;
    }

    private MockHttpServletResponse call(String userId, MockHttpServletRequestBuilder request) throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token))
            .andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }

    private static String text(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
