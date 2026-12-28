package com.fitcore.api.domain.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.ConnectException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.test.web.client.MockRestServiceServer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import com.fitcore.api.domain.trainer.privacy.AiFeature;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import com.fitcore.api.infrastructure.ai.fallback.AiFailureClassifier;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.fitcore.api.infrastructure.ai.fallback.AiFallbackResponseFactory;

class AiControllerFallbackTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AiQualityHook quality = mock(AiQualityHook.class);
    private final SecurityUtils security = mock(SecurityUtils.class);

    @Test
    void forwardsSupplementChatJsonBodyToAi() throws Exception {
        ControllerFixture fixture = controllerWithMockServer();
        String requestBody = "{\"question\":\"와파린 먹는데 오메가3 먹어도 돼?\"}";
        String aiResponse = """
            {
              "answer": "mock answer",
              "sources": [
                {
                  "file": "supplement_interaction_rules.json",
                  "id": "INT_OMEGA3_ANTICOAGULANTS",
                  "type": "interaction_rule"
                }
              ],
              "mode": "full",
              "caution": "mock caution"
            }
            """;

        fixture.server.expect(once(), requestTo("http://ai.test/api/ai/supplement-chat"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(requestBody))
            .andRespond(withSuccess(aiResponse, MediaType.APPLICATION_JSON));

        var response = fixture.controller.supplementChat(requestBody);

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("mode").asText()).isEqualTo("full");
        verify(quality).recordCall(eq("synthetic"), eq(AiFeature.SUPPLEMENT), eq(GenerationStatus.success),
            eq(StatusReasonCode.none), anyLong());
        assertThat(body.path("fallback_reason").isMissingNode()).isTrue();
        assertThat(body.path("sources").get(0).path("id").asText()).isEqualTo("INT_OMEGA3_ANTICOAGULANTS");
        fixture.server.verify();
    }

    @Test
    void forwardsSupplementChatHistoryUnchangedToAi() throws Exception {
        ControllerFixture fixture = controllerWithMockServer();
        String longTurn = "마".repeat(500);
        StringBuilder history = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            String role = i % 2 == 0 ? "user" : "assistant";
            String content = i == 0 ? "마그네슘 먹어도 돼?" : longTurn;
            if (i > 0) {
                history.append(',');
            }
            history.append("{\"role\":\"").append(role).append("\",\"content\":\"").append(content).append("\"}");
        }
        String requestBody = "{\"question\":\"그럼 몇 시에 먹어요?\",\"history\":[" + history + "]}";
        String aiResponse = """
            {
              "answer": "mock answer",
              "sources": [],
              "mode": "full"
            }
            """;

        fixture.server.expect(once(), requestTo("http://ai.test/api/ai/supplement-chat"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json(requestBody, true))
            .andRespond(withSuccess(aiResponse, MediaType.APPLICATION_JSON));

        var response = fixture.controller.supplementChat(requestBody);

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("answer").asText()).isEqualTo("mock answer");
        assertThat(body.path("fallback_reason").isMissingNode()).isTrue();
        fixture.server.verify();
    }

    @Test
    void supplementEmptyBodyDoesNotCallAiUpstream() throws Exception {
        ControllerFixture fixture = controllerWithMockServer();

        var response = fixture.controller.supplementChat("");

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("mode").asText()).isEqualTo("fallback");
        assertThat(body.path("fallback_reason").asText()).isEqualTo("ai_bad_response");
        fixture.server.verify();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "{\"question\":\"magnesium\"", "{\"question\":\"ok\"}{}", "{\"question\":4}",
        "{\"question\":\" \"}", "{\"question\":\"hi\",\"history\":[{\"role\":\"system\",\"content\":\"hello\"}]}",
        "{\"question\":\"ok\",\"image_url\":\"https://example.invalid/image.jpg\"}"
    })
    void malformedChatNeverReachesTheProvider(String body) {
        var fixture = controllerWithMockServer();
        assertThat(fixture.controller.supplementChat(body).getStatusCode().value()).isEqualTo(400);
        fixture.server.verify();
    }

    @Test
    void invalidOrOversizeInputsAreNotProxied() {
        var fixture = controllerWithMockServer();
        assertThat(fixture.controller.parseDiet("{\"text\":\"rice\",\"image_base64\":\"AQID\"}")
            .getStatusCode().value()).isEqualTo(400);
        assertThat(fixture.controller.parseLog("{\"text\":\"" + "a".repeat(4001) + "\"}")
            .getStatusCode().value()).isEqualTo(400);
        assertThat(fixture.controller.supplementChat("{\"question\":\"ok\",\"history\":[" +
            "{\"role\":\"user\",\"content\":\"hi\"},".repeat(12) +
            "{\"role\":\"user\",\"content\":\"hi\"}]}").getStatusCode().value()).isEqualTo(400);
        fixture.server.verify();
    }

    @Test
    void wrongTypedSuccessesAreFallbacks() throws Exception {
        var fixture = controllerWithMockServer();
        fixture.server.expect(anything()).andRespond(withSuccess("{\"items\":[null]}", MediaType.APPLICATION_JSON));
        fixture.server.expect(anything()).andRespond(withSuccess("{\"answer\":null}", MediaType.APPLICATION_JSON));
        assertThat(objectMapper.readTree(fixture.controller.parseDiet("{\"text\":\"밥\"}").getBody())
            .path("fallback_reason").asText()).isEqualTo("ai_schema_mismatch");
        assertThat(objectMapper.readTree(fixture.controller.supplementChat("{\"question\":\"test\"}").getBody())
            .path("mode").asText()).isEqualTo("fallback");
        fixture.server.verify();
    }

    @Test
    void remoteValidationAndRateLimitDoNotTurnIntoFakeSuccessOrEchoDetail() {
        var fixture = controllerWithMockServer();
        for (int status : new int[]{422, 429}) {
            fixture.server.expect(anything()).andRespond(
                org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(
                    org.springframework.http.HttpStatus.valueOf(status)).body("sensitive upstream detail"));
        }
        for (int status : new int[]{422, 429}) {
            var response = fixture.controller.parseDiet("{\"text\":\"밥\"}");
            assertThat(response.getStatusCode().value()).isEqualTo(status);
            assertThat(response.getBody()).doesNotContain("sensitive");
        }
        fixture.server.verify();
    }

    @Test
    void quicklogAi500ReturnsFallback200() throws Exception {
        ControllerFixture fixture = controllerWithMockServer();
        fixture.server.expect(once(), anything()).andRespond(withServerError());

        var response = fixture.controller.parseLog("{\"text\":\"bench 3x10\"}");

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("fallback");
        assertThat(body.path("fallback_reason").asText()).isEqualTo("ai_remote_error");
        verify(quality).recordCall(eq("synthetic"), eq(AiFeature.QUICKLOG), eq(GenerationStatus.fallback),
            eq(StatusReasonCode.ai_remote_error), anyLong());
    }

    @Test
    void supplementMalformedResponseReturnsFallback200() throws Exception {
        ControllerFixture fixture = controllerWithMockServer();
        fixture.server.expect(once(), anything()).andRespond(withSuccess("not-json", MediaType.TEXT_PLAIN));

        var response = fixture.controller.supplementChat("{\"question\":\"magnesium\"}");

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("mode").asText()).isEqualTo("fallback");
        assertThat(body.path("fallback_reason").asText()).isEqualTo("ai_schema_mismatch");
    }

    @Test
    void sttAi500ReturnsUnavailable200() throws Exception {
        ControllerFixture fixture = controllerWithMockServer();
        fixture.server.expect(once(), anything()).andRespond(withServerError());
        MockMultipartFile audio = new MockMultipartFile("audio_file", "voice.webm", "audio/webm", webm());

        var response = fixture.controller.speechToText(audio);

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("unavailable");
        assertThat(body.path("fallbackReason").asText()).isEqualTo("ai_remote_error");
    }

    @Test
    void connectionRefusedClassifiesAsConnectionRefused() {
        StatusReasonCode reason = AiFailureClassifier.classify(
            new ResourceAccessException("I/O error", new ConnectException("Connection refused"))
        );

        assertThat(reason).isEqualTo(StatusReasonCode.ai_connection_refused);
    }

    private static byte[] webm() {
        return new byte[]{0x1a, 0x45, (byte) 0xdf, (byte) 0xa3, (byte) 0x87, 0x42, (byte) 0x82,
            (byte) 0x84, 'w', 'e', 'b', 'm'};
    }

    @Test
    void speechUsesControlledFilenameAndAudioContentType() throws Exception {
        var fixture = controllerWithMockServer();
        fixture.server.expect(requestTo("http://ai.test/api/ai/stt"))
            .andExpect(req -> {
                String body = ((org.springframework.mock.http.client.MockClientHttpRequest) req).getBodyAsString();
                assertThat(body).contains("name=\"audio_file\"", "filename=\"audio.webm\"", "Content-Type: audio/webm")
                    .doesNotContain("personal");
            })
            .andRespond(withSuccess("{\"text\":\"안녕\",\"status\":\"success\"}", MediaType.APPLICATION_JSON));
        var response = fixture.controller.speechToText(new MockMultipartFile("audio_file", "personal.webm",
            "audio/webm;codecs=opus", webm()));
        assertThat(objectMapper.readTree(response.getBody()).path("text").asText()).isEqualTo("안녕");
        fixture.server.verify();
    }

    @Test
    void speechRejectsEmptyNonAudioAndOversizedFilesBeforeForwarding() {
        var fixture = controllerWithMockServer();
        for (MockMultipartFile file : java.util.List.of(
            new MockMultipartFile("audio_file", "x.webm", "audio/webm", new byte[0]),
            new MockMultipartFile("audio_file", "x.webm", "audio/webm", new byte[20]),
            new MockMultipartFile("audio_file", "x.png", "image/png", webm()))) {
            assertThat(fixture.controller.speechToText(file).getStatusCode().value()).isEqualTo(400);
        }
        var big = new MockMultipartFile("audio_file", "audio.webm", "audio/webm", new byte[8 * 1024 * 1024 + 1]);
        assertThat(fixture.controller.speechToText(big).getStatusCode().value()).isEqualTo(413);
        fixture.server.verify();
    }

    @Test
    void healthDoesNotExposeArbitraryProviderMessages() {
        var fixture = controllerWithMockServer();
        fixture.server.expect(anything()).andRespond(withSuccess("{\"llm\":\"private message\"}", MediaType.APPLICATION_JSON));
        assertThat(fixture.controller.aiHealth().getBody()).containsEntry("llm", "unknown");
    }

    @Test
    void htmlOrOfflineHealthCannotLookLikeAnAvailableAi() {
        var fixture = controllerWithMockServer();
        fixture.server.expect(anything()).andRespond(withSuccess("<html>Loading</html>", MediaType.TEXT_HTML));
        fixture.server.expect(anything()).andRespond(withSuccess("{\"ai\":\"down\",\"llm\":\"up\"}", MediaType.APPLICATION_JSON));
        fixture.server.expect(anything()).andRespond(withSuccess(
            "{\"ai\":\"up\",\"llm\":\"up\",\"llmProviderEffective\":\"openai\"}", MediaType.APPLICATION_JSON));
        assertThat(fixture.controller.aiHealth().getBody()).containsEntry("ai", "down");
        assertThat(fixture.controller.aiHealth().getBody()).containsEntry("ai", "down");
        assertThat(fixture.controller.aiHealth().getBody()).containsEntry("ai", "up").containsEntry("llm", "up");
        fixture.server.verify();
    }

    @Test
    void wrongDietUnitCannotCrashTheFrontend() throws Exception {
        var fixture = controllerWithMockServer();
        fixture.server.expect(anything()).andRespond(withSuccess(
            "{\"items\":[{\"food_name\":\"rice\",\"unit\":123}]}", MediaType.APPLICATION_JSON));
        var response = fixture.controller.parseDiet("{\"text\":\"rice\"}");
        assertThat(objectMapper.readTree(response.getBody()).path("status").asText()).isEqualTo("fallback");
    }

    @Test
    void recordingFromSafariIsForwardedAsMp4EvenWithWebmLabel() {
        var fixture = controllerWithMockServer();
        fixture.server.expect(anything()).andExpect(req -> {
            String body = ((org.springframework.mock.http.client.MockClientHttpRequest) req).getBodyAsString();
            assertThat(body).contains("filename=\"audio.m4a\"", "Content-Type: audio/mp4");
        }).andRespond(withSuccess("{\"text\":\"안녕\",\"status\":\"success\"}", MediaType.APPLICATION_JSON));
        var response = fixture.controller.speechToText(new MockMultipartFile("audio_file", "voice_record.webm",
            "audio/webm", new byte[]{0,0,0,20,'f','t','y','p','i','s','o','m',0,0,0,0,'i','s','o','m'}));
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        fixture.server.verify();
    }

    private ControllerFixture controllerWithMockServer() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://ai.test/api/ai");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        when(security.getCurrentUserId()).thenReturn("synthetic");
        AiController controller = new AiController(
            builder.build(),
            objectMapper,
            new AiFallbackResponseFactory(objectMapper),
            mock(com.fitcore.api.domain.routine.service.RoutineService.class), security, quality
        );
        return new ControllerFixture(controller, server);
    }

    private record ControllerFixture(AiController controller, MockRestServiceServer server) {
    }
}
