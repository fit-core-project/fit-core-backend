package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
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
import com.fitcore.api.global.common.response.ErrorResponse;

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

    /**
     * 잠금을 얻지 못했거나 교착의 희생자가 된 쓰기. 모두 되돌려져 저장된 것이 없으므로 캘린더(PtAppointmentController)와 같은
     * 409 로 답한다. 같은 requestId 로 다시 보내도 한 번만 기록된다.
     */
    @ExceptionHandler({ConcurrencyFailureException.class, QueryTimeoutException.class})
    public ResponseEntity<ErrorResponse> handleLockFailure() {
        HttpStatus status = HttpStatus.CONFLICT;
        return ResponseEntity.status(status).body(ErrorResponse.builder()
            .status(status.value())
            .error(status.name())
            .code("TRAINER_PT_BUSY")
            .message("잠시 후 다시 확인해 주세요.")
            .build());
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
