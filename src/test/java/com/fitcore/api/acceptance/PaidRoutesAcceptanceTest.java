package com.fitcore.api.acceptance;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import com.fitcore.api.domain.trainer.ApprovedLinkFixture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Keep Spring's request mappings, filters and real RestClient. Replace only the final HTTP transport. */
@TestPropertySource(properties = {"app.auth.demo-token-enabled=true", "ai.server.url=http://offline.invalid",
    "spring.datasource.url=jdbc:h2:mem:costWire;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
    "fit.trainer.cost.enabled=true", "fit.trainer.cost.evidence.cycle=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.evidence.paid-disabled=true", "fit.trainer.cost.cycle.id=offline-transport",
    "fit.trainer.cost.cycle.grant-usd=53", "fit.trainer.cost.cycle.external-usd=0",
    "fit.trainer.cost.cycle.qa-held-usd=15", "fit.trainer.cost.cycle.reserve-usd=5.30",
    "fit.trainer.cost.cycle.member-limit-usd=28.02", "fit.trainer.cost.cycle.trainer-limit-usd=4.67",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=10000",
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-test-only-transport-value-000000"})
class PaidRoutesAcceptanceTest extends TrainerApprovalSupport {
    private static final String ROUTINE = """
        {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal",
         "timeAvailableMin":30,"goal":"strength"}
        """;
    private static final List<String> ROUTES = List.of("/api/ai/generate-routine", "/api/routines/generate",
        "/api/ai/parse-diet", "/api/ai/parse-log", "/api/ai/supplement-chat", "/api/ai/stt");

    @Autowired JdbcTemplate jdbc;
    @MockitoBean HttpComponentsClientHttpRequestFactory aiRequestFactory;

    @DynamicPropertySource
    static void verifiedTestCycle(DynamicPropertyRegistry properties) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        properties.add("fit.trainer.cost.cycle.starts-at", () -> now.minusSeconds(3600).toString());
        properties.add("fit.trainer.cost.cycle.expires-at", () -> now.plusSeconds(3600).toString());
        for (String feature : List.of("diet", "workout", "supplement", "routine")) {
            String prefix = "fit.trainer.cost.features." + feature + ".";
            properties.add(prefix + "model", () -> "synthetic");
            properties.add(prefix + "input-usd-per-million", () -> "1");
            properties.add(prefix + "output-usd-per-million", () -> "2");
        }
    }

    private final List<String> sent = new ArrayList<>();

    @BeforeEach
    void noNetwork() throws Exception {
        when(aiRequestFactory.createRequest(any(URI.class), any(HttpMethod.class))).thenAnswer(invocation -> {
            URI uri = invocation.getArgument(0);
            var request = new MockClientHttpRequest(invocation.getArgument(1, HttpMethod.class), uri) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    sent.add(uri.getPath());
                    var response = super.executeInternal();
                    String id = getHeaders().getFirst("X-Fitcore-Reservation-Id");
                    if (uri.getPath().endsWith("/stt")) {
                        assertThat(id).isNull();
                        return response;
                    }
                    assertThat(id).isNotBlank();
                    assertThat(jdbc.update("""
                        INSERT INTO ai_dispatch_claims (reservation_id)
                        SELECT reservation_id FROM ai_budget_reservations
                        WHERE reservation_id = ? AND status = 'HELD' AND pool = 'MEMBER'
                          AND model = ? AND max_input = ? AND max_output = ? AND reserved_micro > 0
                        """, id, getHeaders().getFirst("X-Fitcore-Model"),
                        getHeaders().getFirst("X-Fitcore-Max-Input"), getHeaders().getFirst("X-Fitcore-Max-Output")))
                        .isOne();
                    response.getHeaders().set("X-Fitcore-Reservation-Id", id);
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "7");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "4");
                    return response;
                }
            };
            String body = switch (uri.getPath()) {
                case "/api/ai/parse-diet" -> "{\"items\":[]}";
                case "/api/ai/parse-log" -> "{\"diet_logs\":[],\"overall_summary\":\"ok\"}";
                case "/api/ai/supplement-chat" -> "{\"answer\":\"ok\"}";
                case "/api/ai/stt" -> "{\"text\":\"ok\",\"status\":\"success\"}";
                case "/api/ai/generate-routine" -> "{}"; // exercise the single-call catalog fallback
                default -> throw new AssertionError("Unexpected external route");
            };
            var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            request.setResponse(response);
            return request;
        });
    }

    private AbstractMockHttpServletRequestBuilder<?> request(String route) {
        if (route.endsWith("/stt")) {
            return multipart(route).file(new org.springframework.mock.web.MockMultipartFile(
                "audio_file", "sample.wav", "audio/wav", "RIFF0000WAVE".getBytes(StandardCharsets.US_ASCII)));
        }
        String body = switch (route) {
            case "/api/routines/generate", "/api/ai/generate-routine" -> ROUTINE;
            case "/api/ai/supplement-chat" -> "{\"question\":\"synthetic\"}";
            default -> "{\"text\":\"synthetic\"}";
        };
        return post(route).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private int settledCalls() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_budget_reservations"
            + " WHERE status = 'SETTLED' AND charged_micro = 15 AND pool = 'MEMBER'", Integer.class);
    }

    private int used(Actor actor, String feature) throws Exception {
        var usage = body(actor.call(get("/api/trainer/ai-budget/me")).andExpect(status().isOk()));
        assertThat(usage.required("approved").asBoolean()).isTrue();
        assertThat(usage.required("blockReason").isNull()).isTrue();
        for (var limit : usage.required("limits")) {
            if (feature.equals(limit.required("feature").asText())) {
                return limit.required("used").asInt();
            }
        }
        throw new AssertionError("Unexpected feature");
    }

    private int countedFor(Actor actor) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(reserved_calls), 0) FROM ai_request_limits"
            + " WHERE user_id = ? OR bucket_key LIKE ?", Integer.class, actor.id, "%" + actor.id);
    }

    @Test
    void memberTrainerAndOwnerReachEveryPaidRouteWithoutAnyLinkAndPayTheSameWay() throws Exception {
        for (Actor actor : List.of(member, trainer, owner)) {
            int before = settledCalls();
            sent.clear();
            for (String route : ROUTES) {
                actor.call(request(route)).andExpect(status().isOk());
            }
            assertThat(sent).containsExactly("/api/ai/generate-routine", "/api/ai/generate-routine",
                "/api/ai/parse-diet", "/api/ai/parse-log", "/api/ai/supplement-chat", "/api/ai/stt");
            assertThat(settledCalls() - before).isEqualTo(5);
            for (String feature : List.of("ROUTINE", "DIET", "WORKOUT")) {
                assertThat(used(actor, feature)).as(feature).isEqualTo(2);
            }
            assertThat(used(actor, "SUPPLEMENT")).isOne();
            assertThat(used(actor, "IMAGE")).isZero();
        }
        finishWorkout(member, playerPayload(member, saveRoutine(member)));
    }

    @Test
    void aTrainerLinkIsNeitherNeededNorChargedAtAnyStage() throws Exception {
        String diet = "/api/ai/parse-diet";
        String application = applyForMembership(trainer, member);
        member.call(request(diet)).andExpect(status().isOk());
        String link = approveLink(trainer, application);
        // Two trainers are only possible for a member who had both before V38.
        ApprovedLinkFixture.earlierTrainer(jdbc, otherTrainer.id, member.id);
        member.call(request(diet)).andExpect(status().isOk());
        assertThat(used(member, "DIET")).as("Two trainers do not add or double a charge").isEqualTo(2);

        trainer.call(delete(LINKS + "/{id}", link)).andExpect(status().isNoContent());
        member.call(request(diet)).andExpect(status().isOk());
        for (Actor coach : List.of(trainer, otherTrainer)) {
            assertThat(countedFor(coach)).as("The member's calls are never the trainer's").isZero();
        }
        owner.call(submit("/api/admin/trainers/" + otherTrainer.id + "/revoke",
            json.createObjectNode().put("reasonCode", "OWNER_REQUEST"))).andExpect(status().isOk());
        otherTrainer.call(get(ME)).andExpect(status().isUnauthorized());
        member.call(request(diet)).andExpect(status().isOk());

        assertThat(sent).hasSize(4);
        assertThat(used(member, "DIET")).isEqualTo(4);
        member.call(get("/api/profile/me")).andExpect(status().isOk());
    }

    /** The demo login is gone. Its old flag above must not bring it back. */
    @Test
    void suspensionClosesEveryPaidRouteForMemberAndTrainer() throws Exception {
        for (Actor actor : List.of(member, trainer)) {
            owner.call(submit("/api/admin/accounts/" + actor.id + "/suspend",
                json.createObjectNode().put("reasonCode", "OWNER_REQUEST"))).andExpect(status().isOk());
            for (String route : ROUTES) {
                // Suspension also ends every issued session, so the filter answers before the gate.
                actor.call(request(route)).andExpect(status().isUnauthorized());
            }
            assertThat(countedFor(actor)).isZero();
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void oldDemoTokenIsNotALoginAndCannotReachThePaidTransport() throws Exception {
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            "{\"demo\":true,\"sub\":\"interviewer.demo@fit-core.local\"}".getBytes(StandardCharsets.UTF_8));
        String authorization = "Bearer e30." + payload + ".demo";
        mvc.perform(get("/api/exercises/catalog").header(HttpHeaders.AUTHORIZATION, authorization))
            .andExpect(status().isUnauthorized());
        var statuses = new ArrayList<Integer>();
        for (String route : ROUTES) {
            statuses.add(mvc.perform(request(route).header(HttpHeaders.AUTHORIZATION, authorization))
                .andReturn().getResponse().getStatus());
        }
        assertThat(sent).isEmpty();
        assertThat(statuses).containsOnly(401);
    }
}
