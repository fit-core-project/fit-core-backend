package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.GrantRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.History;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.OutcomeRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.ReversalRequest;
import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.Summary;

/** 회원과 트레이너가 읽고 트레이너만 쓴다. 쓰기는 모두 갱신된 요약을 돌려준다. */
@RestController
@PtSessionsEnabled
@RequiredArgsConstructor
@RequestMapping("/api/trainer/pt/links/{linkId}/sessions")
public class PtSessionController {
    private final PtSessionService sessions;

    /** 모든 처리보다 먼저 실행되므로 오류 응답에도 남는다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping("/summary")
    public Summary summary(@PathVariable String linkId) {
        return sessions.summary(linkId);
    }

    @GetMapping("/history")
    public History history(@PathVariable String linkId, @RequestParam(defaultValue = "0") int page,
                           @RequestParam(defaultValue = "20") int size) {
        return sessions.history(linkId, page, size);
    }

    @PostMapping("/grants")
    public Summary grant(@PathVariable String linkId, @Valid @RequestBody GrantRequest request) {
        return sessions.grant(linkId, request);
    }

    @PostMapping("/appointments/{appointmentId}/outcome")
    public Summary recordOutcome(@PathVariable String linkId, @PathVariable String appointmentId,
                                 @Valid @RequestBody OutcomeRequest request) {
        return sessions.recordOutcome(linkId, appointmentId, request);
    }

    @PostMapping("/reversals")
    public Summary reverse(@PathVariable String linkId, @Valid @RequestBody ReversalRequest request) {
        return sessions.reverse(linkId, request);
    }
}
