package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

/** 두 플래그가 모두 켜져야 등록된다. 질문과 답은 저장하거나 로그로 남기지 않는다. */
@RestController
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachAskController {
    private final CoachAskService service;
    private final SecurityUtils securityUtils;

    /** 핸들러보다 먼저 실행되므로 오류 응답도 저장되지 않는다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @PostMapping("/api/trainer/help/ask")
    public CoachAskResponse ask(@RequestBody CoachAskRequest request) {
        return service.ask(securityUtils.getCurrentUserId(), request);
    }
}
