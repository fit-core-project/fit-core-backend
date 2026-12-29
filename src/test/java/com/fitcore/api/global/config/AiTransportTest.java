package com.fitcore.api.global.config;

import java.net.SocketTimeoutException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import com.fitcore.api.domain.trainer.cost.AiBudgetService;
import com.fitcore.api.domain.trainer.cost.BudgetHold;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.domain.trainer.paid.PaidAiRoute;
import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;
import com.fitcore.api.infrastructure.ai.dto.RoutineContext;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import com.fitcore.api.infrastructure.ai.fallback.AiFailureClassifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AiTransportTest {
    private static final String RESERVATION = "11111111-2222-4333-8444-555555555555";

    @Test
    void normalizedBaseUrlAndOptionalRirRoundTripViaRealSpringConverters() {
        PaidAiGate gate = mock(PaidAiGate.class);
        when(gate.reserveCall(PaidAiRoute.GENERATE_ROUTINE)).thenReturn("synthetic-token");
        AdmissionFixture.admitWithoutCredits(gate);
        AiBudgetService budget = mock(AiBudgetService.class);
        when(budget.reserve(anyString(), eq("MEMBER"), eq("ROUTINE")))
            .thenReturn(new BudgetHold(RESERVATION, "synthetic-model", 98304, 4096));
        HttpHeaders receipt = new HttpHeaders();
        receipt.set("X-Fitcore-Reservation-Id", RESERVATION);
        receipt.set("X-Fitcore-Usage", "SETTLED");
        receipt.set("X-Fitcore-Input-Tokens", "1200");
        receipt.set("X-Fitcore-Output-Tokens", "300");
        new ApplicationContextRunner().withUserConfiguration(RestClientConfig.class, PaidAiInterceptor.class)
            .withBean(PaidAiGate.class, () -> gate)
            .withBean(AiBudgetService.class, () -> budget)
            .withPropertyValues("ai.server.url=http://ai.test/api/ai//api/ai")
            .run(ctx -> {
                var builder = ctx.getBean(RestClient.class).mutate();
                var server = MockRestServiceServer.bindTo(builder).build();
                server.expect(requestTo("http://ai.test/api/ai/generate-routine"))
                    .andExpect(header("X-Fitcore-Internal-Token", "synthetic-token"))
                    .andExpect(header("X-Fitcore-Reservation-Id", RESERVATION))
                    .andExpect(header("X-Fitcore-Model", "synthetic-model"))
                    .andExpect(header("X-Fitcore-Max-Input", "98304"))
                    .andExpect(header("X-Fitcore-Max-Output", "4096"))
                    .andExpect(content().json("""
                        {"userId":"sample","timeAvailableMin":30,"equipment":["BARBELL"],
                         "painAreas":[],"domsData":{},"targetMuscles":["chest"],
                         "routineContext":{"version":1,"actorId":"sample","profile":null,"recentSets":[]}}
                        """))
                    .andRespond(withSuccess("""
                        {"routineDraftId":"sample","generationStatus":"success","statusReasonCode":"none",
                         "isFallback":false,"summaryTitle":"루틴","rationaleSummary":["운동"],"totalEstimatedTime":20,
                         "warnings":[],"routineBlocks":[{"order":1,"exerciseId":"47","exerciseName":"푸시업",
                         "primaryMuscles":["chest"],"equipmentType":"BODYWEIGHT","defaultRestSec":90,
                         "exerciseRationale":"운동","substitutionCandidates":[],"prescription":[{"setIndex":1,
                         "setType":"working","targetReps":10,"targetWeightKg":null,"targetRir":null,"targetRestSec":90}]}]}
                        """, MediaType.APPLICATION_JSON).headers(receipt));
                var result = new AiClient(builder.build()).generateRoutine(AiRoutineRequest.builder().userId("sample")
                    .timeAvailableMin(30).targetMuscles(List.of("chest")).equipment(List.of("BARBELL")).build(),
                    new RoutineContext("sample", null, List.of()));
                assertThat(result.getIsFallback()).isFalse();
                assertThat(result.getRoutineBlocks().getFirst().getPrescription().getFirst().getTargetRir()).isEqualTo(2);
                server.verify();
                verify(gate).reserveCall(PaidAiRoute.GENERATE_ROUTINE);
                verify(budget).settle(RESERVATION, "SETTLED", 1200, 300);
            });
    }

    @Test
    void timeoutComesFromTransportOrStatusAndNeverFromReflectedInput() {
        assertThat(AiFailureClassifier.classify(new ResourceAccessException("read", new SocketTimeoutException())))
            .isEqualTo(StatusReasonCode.ai_timeout);
        assertThat(AiFailureClassifier.classify(new HttpServerErrorException(HttpStatus.GATEWAY_TIMEOUT, "upstream")))
            .isEqualTo(StatusReasonCode.ai_timeout);
        assertThat(AiFailureClassifier.classify(new HttpServerErrorException(HttpStatus.BAD_GATEWAY, "timeout")))
            .isEqualTo(StatusReasonCode.ai_remote_error);
    }
}
