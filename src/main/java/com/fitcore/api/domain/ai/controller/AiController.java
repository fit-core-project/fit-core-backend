package com.fitcore.api.domain.ai.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.beans.factory.annotation.Value;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fitcore.api.domain.routine.service.RoutineService;
import com.fitcore.api.domain.trainer.paid.PaidAiException;
import com.fitcore.api.domain.trainer.privacy.AiFeature;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.enums.GenerationStatus;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineRequest;
import com.fitcore.api.infrastructure.ai.dto.AiRoutineResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.infrastructure.ai.enums.StatusReasonCode;
import com.fitcore.api.infrastructure.ai.fallback.AiFailureClassifier;
import com.fitcore.api.infrastructure.ai.fallback.AiFallbackResponseFactory;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/ai")
@Slf4j
public class AiController {
    private final RestClient aiRestClient;
    private final ObjectMapper objectMapper;
    private final AiFallbackResponseFactory fallbackResponseFactory;
    private final RoutineService routineService;
    private final SecurityUtils security;
    private final AiQualityHook quality;

    @Value("${ai.enable-fallback:true}")
    private boolean fallbackEnabled;

    @Value("${ai.server.url:}")
    private String aiServerUrl;

    @Value("${app.env:local}")
    private String appEnv;

    @PostMapping("/supplement-chat")
    public ResponseEntity<String> supplementChat(@RequestBody(required = false) String requestBody) {
        return forwardToPythonServer("/supplement-chat", requestBody, AiEndpoint.SUPPLEMENT);
    }

    @PostMapping("/generate-routine")
    public AiRoutineResponse generateRoutine(@Valid @RequestBody AiRoutineRequest request) {
        return routineService.previewRoutine(request);
    }

    @PostMapping("/parse-log")
    public ResponseEntity<String> parseLog(@RequestBody String requestBody) {
        return forwardToPythonServer("/parse-log", requestBody, AiEndpoint.QUICKLOG);
    }

    @PostMapping("/parse-diet")
    public ResponseEntity<String> parseDiet(@RequestBody String requestBody) {
        return forwardToPythonServer("/parse-diet", requestBody, AiEndpoint.DIET);
    }

    @PostMapping(value = "/stt", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> speechToText(@RequestPart("audio_file") MultipartFile audioFile) {
        long startedAt = System.currentTimeMillis();
        if (audioFile.getSize() > AudioUpload.MAX_BYTES) return clientError(413);
        try {
            return forwardMultipartToPythonServer("/stt", audioFile, startedAt);
        } catch (PaidAiException e) {
            throw e;
        } catch (RestClientResponseException e) {
            return upstreamError(AiEndpoint.STT, e, startedAt);
        } catch (Exception e) {
            return fallback(AiEndpoint.STT, AiFailureClassifier.classify(e), startedAt);
        }
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> aiHealth() {
        String aiStatus = "down";
        String llmStatus = "unknown";
        try {
            ResponseEntity<String> response = aiRestClient.get()
                .uri("/health")
                .retrieve()
                .toEntity(String.class);
            if (response.getStatusCode().is2xxSuccessful()) {
                String responseBody = response.getBody();
                if (responseBody != null && !responseBody.isBlank()) {
                    try {
                        JsonNode node = parseJson(responseBody);
                        if ("up".equals(node.path("ai").asText())) aiStatus = "up";
                        String llm = node.path("llm").asText("");
                        if ("up".equals(aiStatus) && ("up".equals(llm) || "down".equals(llm))) {
                            llmStatus = llm;
                        }
                    } catch (Exception e) {
                        log.debug("event=ai_health_json_parse_skip reason={}", e.getClass().getSimpleName());
                    }
                }
            }
        } catch (Exception e) {
            log.warn(
                "event=ai_health_check endpoint=health reason_category={} fallback_used=false",
                AiFailureClassifier.classify(e).name()
            );
        }
        boolean fallbackEffective = isProdEnv() || fallbackEnabled;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("backend", "up");
        body.put("ai", aiStatus);
        body.put("llm", llmStatus);
        body.put("aiBaseUrlConfigured", aiServerUrl != null && !aiServerUrl.isBlank());
        body.put("aiBaseUrlMode", aiBaseUrlMode());
        body.put("aiBaseUrlSanitized", sanitizeAiRootUrl());
        body.put("aiEffectiveBasePath", "/api/ai");
        body.put("fallbackEnabled", fallbackEnabled);
        body.put("fallbackConfigured", fallbackEnabled);
        body.put("fallbackEffective", fallbackEffective);
        body.put("fallbackPolicy", isProdEnv() ? "always_on_for_safety" : "configured");
        return ResponseEntity.ok(body);
    }

    private boolean isProdEnv() {
        String normalized = appEnv == null ? "" : appEnv.trim().toLowerCase();
        return normalized.equals("prod") || normalized.equals("production");
    }

    private String aiBaseUrlMode() {
        String root = configuredAiRootUrl();
        if (root == null || root.isBlank()) {
            return "not_configured";
        }
        return root.matches("(?i).*/api/ai/?$") ? "misconfigured_contains_api_ai" : "root_plus_api_ai";
    }

    private String sanitizeAiRootUrl() {
        String root = configuredAiRootUrl();
        if (root == null || root.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(root);
            String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
            String host = sanitizeHost(uri.getHost());
            int port = uri.getPort();
            return scheme + "://" + host + (port > -1 ? ":" + port : "");
        } catch (Exception e) {
            return "<AI_BASE_URL_CONFIGURED>";
        }
    }

    private String configuredAiRootUrl() {
        if (aiServerUrl == null || aiServerUrl.isBlank()) {
            return "";
        }
        return aiServerUrl.trim().replaceFirst("(?i)/api/ai/?$", "");
    }

    private String sanitizeHost(String host) {
        if (host == null || host.isBlank()) {
            return "<AI_HOST>";
        }
        String normalized = host.trim().toLowerCase();
        if (normalized.equals("localhost") || normalized.equals("127.0.0.1")) {
            return normalized;
        }
        if (normalized.matches("100\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")) {
            return "<PC_TAILSCALE_IP>";
        }
        return "<AI_HOST>";
    }

    private ResponseEntity<String> forwardToPythonServer(String path, String body, AiEndpoint endpoint) {
        long startedAt = System.currentTimeMillis();
        if (body == null || body.isBlank()) {
            return fallback(endpoint, StatusReasonCode.ai_bad_response, startedAt);
        }
        String outboundBody;
        try {
            JsonNode request = parseJson(body);
            if (!isValidRequest(endpoint, request)) return clientError(400);
            outboundBody = objectMapper.writeValueAsString(request);
        } catch (JsonProcessingException e) {
            return clientError(400);
        }
        try {
            ResponseEntity<String> response = aiRestClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(outboundBody)
                .retrieve()
                .toEntity(String.class);
            String responseBody = response.getBody();
            if (!response.getStatusCode().is2xxSuccessful() || responseBody == null || responseBody.isBlank()) {
                return fallback(endpoint, StatusReasonCode.ai_bad_response, startedAt);
            }
            if (!validateAndRecord(endpoint, responseBody, startedAt)) {
                return fallback(endpoint, StatusReasonCode.ai_schema_mismatch, startedAt);
            }
            if (endpoint == AiEndpoint.DIET) responseBody = filterDietReferences(responseBody);

            return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(responseBody);
        } catch (PaidAiException e) {
            throw e;
        } catch (RestClientResponseException e) {
            return upstreamError(endpoint, e, startedAt);
        } catch (Exception e) {
            return fallback(endpoint, AiFailureClassifier.classify(e), startedAt);
        }
    }

    private ResponseEntity<String> forwardMultipartToPythonServer(String path, MultipartFile audioFile, long startedAt)
        throws Exception {
        var audioResource = AudioUpload.part(audioFile);
        if (audioResource == null) return clientError(400);
        MultiValueMap<String, Object> multipartBody = new LinkedMultiValueMap<>();
        multipartBody.add("audio_file", audioResource);

        ResponseEntity<String> response = aiRestClient.post()
            .uri(path)
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(multipartBody)
            .retrieve()
            .toEntity(String.class);

        String body = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful()
            || body == null
            || body.isBlank()
            || !validateAndRecord(AiEndpoint.STT, body, startedAt)) {
            return fallback(AiEndpoint.STT, StatusReasonCode.ai_bad_response, startedAt);
        }

        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(body);
    }

    private JsonNode parseJson(String body) throws JsonProcessingException {
        return objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(body);
    }

    private boolean isValidRequest(AiEndpoint endpoint, JsonNode node) {
        if (!node.isObject()) return false;
        if (endpoint != AiEndpoint.SUPPLEMENT) {
            return node.size() == 1 && validText(node.path("text"), 4000);
        }
        if (!validText(node.path("question"), 4000)) return false;
        if (!node.has("history")) return node.size() == 1;
        if (node.size() != 2) return false;
        JsonNode history = node.get("history");
        if (history.isNull()) return true;
        if (!history.isArray() || history.size() > 12) return false;
        for (JsonNode turn : history) {
            String role = turn.path("role").asText();
            if (turn.size() != 2 || !("user".equals(role) || "assistant".equals(role))
                || !validText(turn.path("content"), 2000)) return false;
        }
        return true;
    }

    private boolean validText(JsonNode node, int maxLength) {
        return node.isTextual() && !node.textValue().isBlank() && node.textValue().length() <= maxLength;
    }

    private boolean validateAndRecord(AiEndpoint endpoint, String body, long startedAt) {
        try {
            JsonNode root = parseJson(body);
            boolean valid = switch (endpoint) {
                case QUICKLOG -> root.path("diet_logs").isArray() && root.path("overall_summary").isTextual()
                    && (!root.has("workout_logs") || root.path("workout_logs").isArray());
                case DIET -> validDietItems(root.path("items"));
                case SUPPLEMENT -> validText(root.path("answer"), 32000)
                    && (!root.hasNonNull("sources") || root.path("sources").isArray());
                case STT -> root.path("text").isTextual() && switch (root.path("status").asText()) {
                    case "success", "unavailable" -> true;
                    default -> false;
                };
            };
            if (valid) {
                boolean degraded = "fallback".equals(root.path("mode").asText())
                    || "fallback".equals(root.path("status").asText())
                    || "unavailable".equals(root.path("status").asText());
                recordOutcome(endpoint, degraded ? GenerationStatus.fallback : GenerationStatus.success,
                    degraded ? StatusReasonCode.unknown_ai_error : StatusReasonCode.none, startedAt);
            }
            return valid;
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    private boolean validDietItems(JsonNode items) {
        if (!items.isArray()) return false;
        for (JsonNode item : items) {
            if (!validText(item.path("food_name"), 255)) return false;
            for (String field : new String[]{"unit", "source", "time_of_day", "meal_type"}) {
                if (item.hasNonNull(field) && !item.get(field).isTextual()) return false;
            }
            for (String field : new String[]{"amount", "kcal", "protein_g", "carbs_g", "fat_g"}) {
                if (item.hasNonNull(field) && (!item.get(field).isNumber()
                    || !Double.isFinite(item.get(field).doubleValue()) || item.get(field).doubleValue() < 0)) return false;
            }
        }
        return true;
    }

    /** A response without any reference is relayed exactly as received. */
    private String filterDietReferences(String body) throws JsonProcessingException {
        JsonNode root = parseJson(body);
        return DietReference.filter(root.path("items")) ? objectMapper.writeValueAsString(root) : body;
    }

    private ResponseEntity<String> upstreamError(AiEndpoint endpoint, RestClientResponseException e, long startedAt) {
        int status = e.getStatusCode().value();
        return switch (status) {
            case 400, 413, 415, 422, 429 -> clientError(status);
            default -> fallback(endpoint, AiFailureClassifier.classify(e), startedAt);
        };
    }

    private ResponseEntity<String> clientError(int status) {
        String code = status == 429 ? "AI_RATE_LIMIT" : "INVALID_AI_INPUT";
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
            .body("{\"status\":" + status + ",\"code\":\"" + code + "\"}");
    }

    private void recordOutcome(AiEndpoint endpoint, GenerationStatus status, StatusReasonCode reason, long startedAt) {
        quality.recordCall(security.getCurrentUserId(), AiFeature.valueOf(endpoint.name()), status, reason,
            Math.max(0, System.currentTimeMillis() - startedAt));
    }

    private ResponseEntity<String> fallback(AiEndpoint endpoint, StatusReasonCode reason, long startedAt) {
        recordOutcome(endpoint, GenerationStatus.fallback, reason, startedAt);
        long elapsedMs = Math.max(0, System.currentTimeMillis() - startedAt);
        log.warn(
            "event=ai_fallback endpoint={} reason_category={} elapsed_ms={} fallback_used=true",
            endpoint.logName,
            reason.name(),
            elapsedMs
        );

        String body = switch (endpoint) {
            case QUICKLOG -> fallbackResponseFactory.quicklog(reason);
            case DIET -> fallbackResponseFactory.diet(reason);
            case SUPPLEMENT -> fallbackResponseFactory.supplement(reason);
            case STT -> fallbackResponseFactory.stt(reason);
        };

        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(body);
    }

    private enum AiEndpoint {
        QUICKLOG("parse-log"),
        DIET("parse-diet"),
        SUPPLEMENT("supplement-chat"),
        STT("stt");

        private final String logName;

        AiEndpoint(String logName) {
            this.logName = logName;
        }
    }
}
