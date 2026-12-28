package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

/** 두 플래그가 모두 켜져야 등록된다. 질문 원문은 받지 않고, 정해진 주제 하나만 받는다. */
@RestController
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachInquiryController {
    private final CoachInquiryService service;
    private final SecurityUtils securityUtils;

    /** 문자열로 받아 직접 확인한다. enum 으로 받으면 숫자 순번이 통과하거나 받은 값이 오류 메시지에 남을 수 있다. */
    public record InsightRequest(String topic) {
    }

    /** 핸들러보다 먼저 실행되므로 오류 응답도 저장되지 않는다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @PostMapping("/api/trainer/help/links/{linkId}/insights")
    public CoachInsight insight(@PathVariable String linkId, @RequestBody InsightRequest request) {
        return service.answer(securityUtils.getCurrentUserId(), linkId, request.topic());
    }
}
