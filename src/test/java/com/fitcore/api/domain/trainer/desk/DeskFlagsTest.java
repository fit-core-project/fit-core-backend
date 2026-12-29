package com.fitcore.api.domain.trainer.desk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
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
import com.fitcore.api.domain.trainer.link.service.RoutineHandover;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/** PT 가 꺼진 서버. 볼 수 없는 숫자를 0 으로 보여 주지 않고, 나머지 기능은 그대로 쓸 수 있다. */
@SpringBootTest(properties = {"fit.trainer.enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DeskFlagsTest {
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

    @Test
    void lessonsAreUnknownRatherThanZeroWhilePtIsOff() throws Exception {
        String trainer = user("TRAINER");
        jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
            trainer, LocalDateTime.of(2026, 12, 29, 0, 0));
        String member = user("MEMBER");
        privacy.grant(member, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        String code = ok(send(trainer, post("/api/trainer/members/code"), ""), 200).path("code").asText();
        String application = ok(send(member, post("/api/trainer/members/applications"),
            "{\"code\":\"%s\"}".formatted(code)), 200).path("applicationId").asText();
        String link = ok(send(trainer, post("/api/trainer/members/{id}/approve", application), ""), 200)
            .path("linkId").asText();

        JsonNode seen = ok(send(trainer, get("/api/trainer/desk"), ""), 200);
        assertThat(seen.path("ptEnabled").asBoolean()).isFalse();
        assertThat(seen.path("outcomesEnabled").asBoolean()).isFalse();
        assertThat(seen.path("members")).hasSize(1);
        assertThat(seen.path("members").get(0).path("ledgerVersion").isNull()).isTrue();
        assertThat(seen.path("lessons")).isEmpty();
        assertThat(seen.path("pendingProposals").isNull()).isTrue();
        assertThat(seen.path("missingOutcomes").isNull()).isTrue();

        for (String path : List.of("/series", "/series/preview")) {
            MockHttpServletResponse refused = send(trainer, post("/api/trainer/desk/links/" + link + path), "{}");
            assertThat(ok(refused, 503).path("code").asText()).isEqualTo("DESK_PT_UNAVAILABLE");
            // 권한이 먼저다.
            assertThat(ok(send(member, post("/api/trainer/desk/links/" + link + path), "{}"), 403).path("code").asText())
                .isEqualTo("DESK_FORBIDDEN");
        }
        ok(send(trainer, post("/api/trainer/desk/links/{link}/notes", link),
            "{\"requestId\":\"%s\",\"body\":\"메모\"}".formatted(UUID.randomUUID())), 201);
    }

    @Test
    void nothingIsRegisteredUnlessTheFlagIsExplicitlyTrue() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(DeskController.class,
            DeskGate.class, DeskOverviewService.class, DeskSeriesService.class, DeskDeliveryService.class,
            DeskNoteService.class, RoutineHandover.class);
        for (String value : List.of("fit.trainer.pt.enabled=true", "fit.trainer.enabled=false", "fit.trainer.enabled=")) {
            runner.withPropertyValues(value).run(context -> assertThat(context).hasNotFailed()
                .doesNotHaveBean(DeskController.class).doesNotHaveBean(DeskGate.class)
                .doesNotHaveBean(DeskOverviewService.class).doesNotHaveBean(DeskSeriesService.class)
                .doesNotHaveBean(DeskDeliveryService.class).doesNotHaveBean(DeskNoteService.class)
                .doesNotHaveBean(RoutineHandover.class));
        }
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test")
            .name("SECRET name").nickname("별칭").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, access_epoch = access_epoch + 1 WHERE user_id = ?",
            role, userId);
        return userId;
    }

    private MockHttpServletResponse send(String userId, MockHttpServletRequestBuilder request, String body)
        throws Exception {
        String token = tokens.createToken(new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(userId).orElseThrow()), null, List.of()), null);
        return mockMvc.perform(request.header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response, int status) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }
}
