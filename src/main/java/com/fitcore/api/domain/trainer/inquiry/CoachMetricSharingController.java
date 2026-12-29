package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrantService.Sharing;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 회원 본인이 연결 하나의 코치 도우미 공유를 보고 바꾼다. 트레이너용 조회는 없다. */
@RestController
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachMetricSharingController {
    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private final CoachMetricGrantService service;
    private final SecurityUtils securityUtils;

    /** 핸들러보다 먼저 실행되므로 오류 응답도 저장되지 않는다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping("/api/trainer/help/sharing/{linkId}")
    public Sharing current(@PathVariable String linkId) {
        return service.current(securityUtils.getCurrentUserId(), linkId);
    }

    /** 동의이므로 빠진 값, null, "true" 나 1 을 켜짐이나 꺼짐으로 바꿔 읽지 않는다. 세 값이 모두 정확히 있어야 한다. */
    @PutMapping(path = "/api/trainer/help/sharing/{linkId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Sharing save(@PathVariable String linkId, @RequestBody byte[] body) {
        JsonNode request = read(body);
        JsonNode version = request.path("version");
        JsonNode bodyTrend = request.path("bodyTrend");
        JsonNode nutritionTargets = request.path("nutritionTargets");
        if (!request.isObject() || request.size() != 3 || !version.isTextual() || !bodyTrend.isBoolean()
            || !nutritionTargets.isBoolean()) {
            throw invalid();
        }
        return service.save(securityUtils.getCurrentUserId(), linkId, version.textValue(), bodyTrend.booleanValue(),
            nutritionTargets.booleanValue());
    }

    private static JsonNode read(byte[] body) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
    }
}
