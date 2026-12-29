package com.fitcore.api.domain.trainer.sessions;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

import com.fitcore.api.domain.trainer.sessions.PtSessionDtos.OutcomeRequest;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.PastLessons;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.Settlement;
import com.fitcore.api.domain.trainer.sessions.PtSettlementDtos.Settlements;
import com.fitcore.api.global.common.response.ErrorResponse;

/**
 * 멈춘 연결의 정산. 회원과 트레이너가 읽고 트레이너만 쓴다.
 *
 * <p>연결 API 아래에 있지만 PT 플래그도 모두 켜져 있어야 한다. 하나라도 꺼지면 서비스 빈이 없어 모든 경로가 404 다.
 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequestMapping("/api/trainer/links")
public class PtSettlementController {
    private final ObjectProvider<PtSettlementService> settlements;

    /** 모든 처리보다 먼저 실행되므로 오류 응답에도 남는다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    /** 잠금을 얻지 못한 쓰기는 모두 되돌려졌다. 같은 requestId 로 다시 보내면 한 번만 기록된다. */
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

    @GetMapping("/pt-settlements")
    public Settlements list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return service().list(page, size);
    }

    @GetMapping("/{linkId}/pt-settlement")
    public Settlement settlement(@PathVariable String linkId) {
        return service().settlement(linkId);
    }

    @GetMapping("/{linkId}/pt-settlement/lessons")
    public PastLessons lessons(@PathVariable String linkId, @RequestParam(defaultValue = "0") int page,
                               @RequestParam(defaultValue = "20") int size) {
        return service().lessons(linkId, page, size);
    }

    @PostMapping("/{linkId}/pt-settlement/lessons/{appointmentId}/outcome")
    public Settlement recordOutcome(@PathVariable String linkId, @PathVariable String appointmentId,
                                    @Valid @RequestBody OutcomeRequest request) {
        return service().recordOutcome(linkId, appointmentId, request);
    }

    private PtSettlementService service() {
        PtSettlementService service = settlements.getIfAvailable();
        if (service == null) {
            throw PtSessionGate.error(HttpStatus.NOT_FOUND);
        }
        return service;
    }
}
