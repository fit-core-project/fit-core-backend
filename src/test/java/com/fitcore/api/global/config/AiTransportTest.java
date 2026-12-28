package com.fitcore.api.global.config;

import java.net.SocketTimeoutException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import com.fitcore.api.infrastructure.ai.client.AiClient;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import com.fitcore.api.infrastructure.ai.fallback.AiFailureClassifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AiTransportTest {
    @Test
    void normalizedBaseUrlAndOptionalRirRoundTripViaRealSpringConverters() {
        new ApplicationContextRunner().withUserConfiguration(RestClientConfig.class)
            .withPropertyValues("ai.server.url=http://ai.test/api/ai//api/ai")
            .run(ctx -> {
                var builder = ctx.getBean(RestClient.class).mutate();
                var server = MockRestServiceServer.bindTo(builder).build();
                server.expect(requestTo("http://ai.test/api/ai/generate-routine"))
                    .andExpect(content().json("""
                        {"userId":"sample","timeAvailableMin":30,"equipment":["BARBELL"],
                         "painAreas":[],"domsData":{},"targetMuscles":["chest"]}
                        """))
                    .andRespond(withSuccess("""
                        {"routineDraftId":"sample","generationStatus":"success","statusReasonCode":"none",
                         "isFallback":false,"summaryTitle":"루틴","rationaleSummary":["운동"],"totalEstimatedTime":20,
                         "warnings":[],"routineBlocks":[{"order":1,"exerciseId":"47","exerciseName":"푸시업",
                         "primaryMuscles":["chest"],"equipmentType":"BODYWEIGHT","defaultRestSec":90,
                         "exerciseRationale":"운동","substitutionCandidates":[],"prescription":[{"setIndex":1,
                         "setType":"working","targetReps":10,"targetWeightKg":null,"targetRir":null,"targetRestSec":90}]}]}
                        """, MediaType.APPLICATION_JSON));
                var result = new AiClient(builder.build()).generateRoutine(AiRoutineRequest.builder().userId("sample")
                    .timeAvailableMin(30).targetMuscles(List.of("chest")).equipment(List.of("BARBELL")).build());
                assertThat(result.getIsFallback()).isFalse();
                assertThat(result.getRoutineBlocks().getFirst().getPrescription().getFirst().getTargetRir()).isEqualTo(2);
                server.verify();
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
