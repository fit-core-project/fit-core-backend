package com.fitcore.api.domain.trainer.pt;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;

import java.util.List;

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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.CreateRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.DecisionRequest;
import com.fitcore.api.domain.trainer.pt.PtAppointmentRequests.RescheduleRequest;
import com.fitcore.api.global.common.response.ErrorResponse;

/** 두 플래그 중 하나라도 꺼져 있으면 빈이 등록되지 않아 모든 경로가 404 다. */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"fit.trainer.enabled", "fit.trainer.pt.enabled"}, havingValue = "true")
@RequestMapping("/api/trainer/pt/links/{linkId}/appointments")
public class PtAppointmentController {
    private final PtAppointmentService service;

    /** 모든 처리 메서드보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    /**
     * 잠금을 얻지 못했거나 교착의 희생자가 된 쓰기. 트랜잭션이 모두 되돌려져 저장된 것이 없으므로 다른 409 처럼 다시 조회하면
     * 된다. 같은 요청을 여기서 되풀이하지는 않는다.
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

    /** 누락된 값도 다른 잘못된 날짜와 같은 400 이 되도록 문자열로 받는다. */
    @GetMapping
    public List<PtAppointmentView> list(@PathVariable String linkId, @RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to) {
        return service.list(linkId, PtSlot.parseDate(from), PtSlot.parseDate(to));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public PtAppointmentView create(@PathVariable String linkId, @RequestBody CreateRequest request) {
        return service.create(linkId, request);
    }

    @PostMapping("/{id}/reschedule")
    public PtAppointmentView reschedule(@PathVariable String linkId, @PathVariable String id,
                                        @RequestBody RescheduleRequest request) {
        return service.reschedule(linkId, id, request);
    }

    @PostMapping("/{id}/accept")
    public PtAppointmentView accept(@PathVariable String linkId, @PathVariable String id,
                                    @RequestBody DecisionRequest request) {
        return service.accept(linkId, id, request);
    }

    @PostMapping("/{id}/decline")
    public PtAppointmentView decline(@PathVariable String linkId, @PathVariable String id,
                                     @RequestBody DecisionRequest request) {
        return service.decline(linkId, id, request);
    }

    @PostMapping("/{id}/cancel")
    public PtAppointmentView cancel(@PathVariable String linkId, @PathVariable String id,
                                    @RequestBody DecisionRequest request) {
        return service.cancel(linkId, id, request);
    }
}
