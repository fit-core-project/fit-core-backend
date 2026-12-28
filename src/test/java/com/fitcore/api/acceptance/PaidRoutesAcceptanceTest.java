package com.fitcore.api.acceptance;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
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
    "ai.paid.account-per-day=100", "ai.paid.trainer-per-day=1000", "ai.paid.global-per-day=10000",
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-test-only-transport-value-000000"})
class PaidRoutesAcceptanceTest extends TrainerApprovalSupport {
    private static final String ROUTINE = """
        {"targetSplitLabel":"push","targetMuscles":["chest"],"readinessLevel":"normal",
         "timeAvailableMin":30,"goal":"strength"}
        """;
    private static final List<String> ROUTES = List.of("/api/ai/generate-routine", "/api/routines/generate",
        "/api/ai/parse-diet", "/api/ai/parse-log", "/api/ai/supplement-chat", "/api/ai/stt");

    @MockitoBean HttpComponentsClientHttpRequestFactory aiRequestFactory;
    private final List<String> sent = new ArrayList<>();

    @BeforeEach
    void noNetwork() throws Exception {
        when(aiRequestFactory.createRequest(any(URI.class), any(HttpMethod.class))).thenAnswer(invocation -> {
            URI uri = invocation.getArgument(0);
            sent.add(uri.getPath());
            var request = new MockClientHttpRequest(invocation.getArgument(1, HttpMethod.class), uri);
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

    private void expectDenied(Actor actor) throws Exception {
        var statuses = new ArrayList<Integer>();
        int before = sent.size();
        for (String route : ROUTES) {
            statuses.add(actor.call(request(route)).andReturn().getResponse().getStatus());
        }
        assertThat(sent).as("No transport requests on rejection").hasSize(before);
        assertThat(statuses).containsOnly(403);
    }

    @Test
    void signedInMemberCannotReachAnyPaidRouteBeforeApprovalButCanStillUsePersonalRecords() throws Exception {
        expectDenied(member);
        finishWorkout(member, playerPayload(member, saveRoutine(member)));
    }

    @Test
    void sameSignedLoginLosesAllSixRoutesOnReleaseAndOnTrainerRevocation() throws Exception {
        String application = applyForMembership(trainer, member);
        expectDenied(member);
        String link = approveLink(trainer, application);
        for (String route : ROUTES) {
            member.call(request(route)).andExpect(status().isOk());
        }
        assertThat(sent).containsExactly("/api/ai/generate-routine", "/api/ai/generate-routine",
            "/api/ai/parse-diet", "/api/ai/parse-log", "/api/ai/supplement-chat", "/api/ai/stt");
        trainer.call(delete(LINKS + "/{id}", link)).andExpect(status().isNoContent());
        expectDenied(member);
        assertThat(connect(trainer, member)).isNotEqualTo(link);
        member.call(request("/api/ai/parse-log")).andExpect(status().isOk());
        assertThat(sent).hasSize(7);
        owner.call(submit("/api/admin/trainers/" + trainer.id + "/revoke",
            json.createObjectNode().put("reasonCode", "OWNER_REQUEST"))).andExpect(status().isOk());
        expectDenied(member);
        trainer.call(get(ME)).andExpect(status().isUnauthorized());
        member.call(get("/api/profile/me")).andExpect(status().isOk());
    }

    @Test
    void enabledDemoLoginCannotReachThePaidTransport() throws Exception {
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
            "{\"demo\":true,\"sub\":\"interviewer.demo@fit-core.local\"}".getBytes(StandardCharsets.UTF_8));
        String authorization = "Bearer e30." + payload + ".demo";
        mvc.perform(get("/api/exercises/catalog").header(HttpHeaders.AUTHORIZATION, authorization))
            .andExpect(status().isOk());
        var statuses = new ArrayList<Integer>();
        for (String route : ROUTES) {
            statuses.add(mvc.perform(request(route).header(HttpHeaders.AUTHORIZATION, authorization))
                .andReturn().getResponse().getStatus());
        }
        assertThat(sent).isEmpty();
        assertThat(statuses).containsOnly(403);
    }
}
