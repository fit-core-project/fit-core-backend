package com.fitcore.api.acceptance;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import com.fitcore.api.domain.trainer.sandbox.SandboxPersona;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The real gates and ledgers. Only the last HTTP transport is replaced, so no request leaves this machine. */
@TestPropertySource(properties = {"ai.server.url=http://offline.invalid", "ai.limits.user-per-minute=1000",
    "ai.limits.global-per-minute=1000", // the bean outlives one test, and refused calls count here too
    "fit.trainer.analytics-enabled=true",
    "fit.trainer.cost.enabled=true", "fit.trainer.cost.evidence.cycle=true",
    "fit.trainer.cost.evidence.usage=true", "fit.trainer.cost.evidence.prices=true",
    "fit.trainer.cost.evidence.paid-disabled=true", "fit.trainer.cost.cycle.id=sandbox-transport",
    "fit.trainer.cost.cycle.grant-usd=53", "fit.trainer.cost.cycle.external-usd=0",
    "fit.trainer.cost.cycle.qa-held-usd=15", "fit.trainer.cost.cycle.reserve-usd=5.30",
    "fit.trainer.cost.cycle.member-limit-usd=28.02", "fit.trainer.cost.cycle.trainer-limit-usd=4.67",
    "fit.trainer.cost.features.diet.model=synthetic", "fit.trainer.cost.features.diet.max-input=500",
    "fit.trainer.cost.features.diet.max-output=500", "fit.trainer.cost.features.diet.input-usd-per-million=10",
    "fit.trainer.cost.features.diet.output-usd-per-million=10",
    "ai.paid.account-per-day=100", "ai.paid.global-per-day=10000",
    "FITCORE_AI_INTERNAL_TOKEN=synthetic-test-only-transport-value-000000"})
abstract class SandboxPaidSupport extends SandboxJourneySupport {
    /** Counts, money, dispatches and credits. Nothing in the sandbox may lower or remove any of it. */
    static final List<String> FINANCIAL = List.of("ai_request_limits", "ai_budget_lock", "ai_budget_cycles",
        "ai_budget_reservations", "ai_dispatch_claims", "trainer_credit_accounts", "trainer_credit_adjustments",
        "trainer_credit_charges");

    @MockitoBean HttpComponentsClientHttpRequestFactory aiRequestFactory;

    final List<String> sent = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void currentCycle(DynamicPropertyRegistry properties) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        properties.add("fit.trainer.cost.cycle.starts-at", () -> now.minusSeconds(3600).toString());
        properties.add("fit.trainer.cost.cycle.expires-at", () -> now.plusSeconds(3600).toString());
    }

    @BeforeEach
    void noNetwork() throws Exception {
        when(aiRequestFactory.createRequest(any(URI.class), any(HttpMethod.class))).thenAnswer(invocation -> {
            URI uri = invocation.getArgument(0);
            var response = new MockClientHttpResponse("{\"items\":[]}".getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            var request = new MockClientHttpRequest(invocation.getArgument(1, HttpMethod.class), uri) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    sent.add(uri.getPath());
                    String id = getHeaders().getFirst("X-Fitcore-Reservation-Id");
                    jdbc.update("INSERT INTO ai_dispatch_claims (reservation_id) VALUES (?)", id);
                    response.getHeaders().set("X-Fitcore-Reservation-Id", id);
                    response.getHeaders().set("X-Fitcore-Usage", "SETTLED");
                    response.getHeaders().set("X-Fitcore-Input-Tokens", "7");
                    response.getHeaders().set("X-Fitcore-Output-Tokens", "4");
                    return super.executeInternal();
                }
            };
            request.setResponse(response);
            return request;
        });
    }

    ResultActions askAi(Actor actor) throws Exception {
        return actor.call(post("/api/ai/parse-diet").contentType(MediaType.APPLICATION_JSON)
            .content("{\"text\":\"synthetic\"}"));
    }

    static final String USAGE = "/api/trainer/ai-budget/me";

    /** Earlier calls today, as the ledger would have stored them. */
    void alreadyUsed(Actor actor, String bucket, int calls) {
        jdbc.update("INSERT INTO ai_request_limits (bucket_key, usage_date, user_id, reserved_calls) VALUES (?, ?, ?, ?)",
            bucket + ":" + actor.id, today(), actor.id, calls);
    }

    int counted(Actor actor, String bucket) {
        return jdbc.queryForList("SELECT reserved_calls FROM ai_request_limits WHERE bucket_key = ? AND usage_date = ?",
            Integer.class, bucket + ":" + actor.id, today()).stream().mapToInt(Integer::intValue).sum();
    }

    static String scopeOf(Persona persona) {
        return persona.key == SandboxPersona.TRAINER ? "SANDBOX_TRAINER" : "SANDBOX_MEMBER";
    }

    /** What the usage endpoint says about one feature for whoever this request acts as. */
    void expectUsage(Actor actor, String scope, String feature, int limit, int used, int remaining) throws Exception {
        var usage = body(actor.call(get(USAGE)).andExpect(status().isOk()));
        assertThat(usage.required("quotaScope").asText()).isEqualTo(scope);
        assertThat(usage.required("unlimited").isBoolean()).isTrue();
        assertThat(usage.required("unlimited").asBoolean())
            .isEqualTo(List.of("MASTER", "SANDBOX_TRAINER", "SANDBOX_MEMBER").contains(scope));
        var shown = usage.required("limits").valueStream()
            .filter(entry -> feature.equals(entry.required("feature").asText())).findFirst().orElseThrow();
        assertThat(List.of(shown.required("limit").asInt(), shown.required("used").asInt(),
            shown.required("remaining").asInt())).containsExactly(limit, used, remaining);
    }

    /** A member, or somebody nobody pays for, learns only whether the AI is open. No limit, count or balance. */
    void expectNoNumbers(Actor actor, String blockReason) throws Exception {
        var usage = body(actor.call(get(USAGE)).andExpect(status().isOk()));
        assertThat(usage.required("quotaScope").asText()).isEqualTo("ACCOUNT");
        assertThat(usage.required("unlimited").asBoolean()).isFalse();
        assertThat(usage.required("limits").isArray()).isTrue();
        assertThat(usage.required("limits")).isEmpty();
        assertThat(usage.required("blockReason").textValue()).isEqualTo(blockReason);
        assertThat(usage.required("approved").asBoolean()).isEqualTo(!"AI_TRAINER_REQUIRED".equals(blockReason));
    }

    /** Refused before anything was counted, held or sent. */
    void expectNobodyPays(Actor actor) throws Exception {
        int calls = sent.size();
        var before = financialRows();
        expectNoNumbers(actor, "AI_TRAINER_REQUIRED");
        askAi(actor).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AI_TRAINER_REQUIRED"));
        assertThat(sent).hasSize(calls);
        assertThat(financialRows()).isEqualTo(before);
    }

    Map<String, List<String>> financialRows() {
        return FINANCIAL.stream().collect(Collectors.toMap(table -> table, table ->
            jdbc.queryForList("SELECT * FROM " + table).stream().map(Object::toString).sorted().toList()));
    }
}
