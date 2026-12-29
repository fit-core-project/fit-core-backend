package com.fitcore.api.domain.weight.trainer;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import java.util.List;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.Prescription;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.PrescriptionRequest;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.Sharing;
import com.fitcore.api.domain.weight.trainer.WeightPrescriptionDtos.SharingRequest;
import com.fitcore.api.global.common.response.ErrorResponse;

/**
 * 회원은 허락을 켜고 끄며 자기 처방을 읽는다. 트레이너는 허락한 회원의 처방만 읽고 쓴다. 관리자용 조회는 없다.
 * {memberId} 와 본문의 trainerId 자리에는 상대와의 linkId 를 보내도 된다.
 *
 * <p>fit.trainer.enabled 를 조건으로 걸지 않는다. 꺼 둔 동안 끄지 못하면 다시 켰을 때 허락이 되살아난다.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/weight")
class WeightPrescriptionController {
    private final WeightTrainerPermissions permissions;
    private final WeightPrescriptionService prescriptions;
    private final WeightMemberAlias alias;

    /** 모든 처리보다 먼저 실행되므로 오류 응답에도 남는다. */
    @ModelAttribute
    void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @ExceptionHandler(WeightSharingException.class)
    ResponseEntity<ErrorResponse> handle(WeightSharingException e) {
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    /** 잠금을 얻지 못했거나 동시에 처음 켠 요청. 모두 되돌려져 저장된 것이 없으므로 다시 보내면 된다. */
    @ExceptionHandler({ConcurrencyFailureException.class, QueryTimeoutException.class, DuplicateKeyException.class})
    ResponseEntity<ErrorResponse> handleLockFailure() {
        return handle(WeightSharingException.busy());
    }

    // ---- 회원 ----

    @GetMapping("/sharing")
    Sharing sharing() {
        return permissions.sharing();
    }

    @PutMapping("/sharing")
    Sharing changeSharing(@Valid @RequestBody SharingRequest request) {
        return request.enabled() ? permissions.enable(request.trainerId()) : permissions.disable();
    }

    @GetMapping("/prescriptions")
    List<Prescription> mine() {
        return prescriptions.mine();
    }

    // ---- 트레이너 ----

    @GetMapping("/members/{memberId}/prescriptions")
    List<Prescription> ofMember(@PathVariable String memberId) {
        return prescriptions.ofMember(alias.memberId(memberId));
    }

    @PutMapping("/members/{memberId}/prescriptions/{exerciseId}")
    Prescription save(@PathVariable String memberId, @PathVariable String exerciseId,
                      @Valid @RequestBody PrescriptionRequest request) {
        return prescriptions.save(alias.memberId(memberId), exerciseId, request);
    }

    @DeleteMapping("/members/{memberId}/prescriptions/{exerciseId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String memberId, @PathVariable String exerciseId) {
        prescriptions.delete(alias.memberId(memberId), exerciseId);
    }
}
