package com.fitcore.api.domain.weight.feedback;

import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

import jakarta.validation.Valid;

/** 본인의 추천 결과와 분석 동의만 다룬다. 대상 사용자 id 를 요청에서 받지 않는다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/weight")
public class WeightFeedbackController {
    private final WeightFeedbackService feedback;
    private final WeightAnalyticsService analytics;
    private final SecurityUtils securityUtils;

    /** @param enabled JSON true 와 false 만 받는다. Boolean 으로 받으면 "true" 나 1 도 동의로 바뀐다. */
    public record ConsentRequest(Object enabled) {
    }

    public record ConsentResponse(boolean enabled) {
    }

    @GetMapping("/analytics-consent")
    public ConsentResponse consent() {
        return new ConsentResponse(analytics.consented(securityUtils.getCurrentUserId()));
    }

    @PutMapping("/analytics-consent")
    public ConsentResponse changeConsent(@RequestBody ConsentRequest request) {
        if (!(request.enabled() instanceof Boolean enabled)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        return new ConsentResponse(analytics.changeConsent(securityUtils.getCurrentUserId(), enabled));
    }

    @GetMapping("/analytics")
    public WeightAnalytics analytics() {
        return analytics.summary(securityUtils.getCurrentUserId());
    }

    @PostMapping("/feedback")
    public Map<String, Object> submit(@Valid @RequestBody WeightFeedbackRequest request) {
        return feedback.submit(request);
    }

    @GetMapping("/feedback")
    public List<Map<String, Object>> mine() {
        return feedback.mine();
    }
}
