package com.fitcore.api.domain.trainer.desk;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.desk.DeskDtos.Accepted;
import com.fitcore.api.domain.trainer.desk.DeskDtos.DecisionRequest;
import com.fitcore.api.domain.trainer.desk.DeskDtos.DeliveryList;
import com.fitcore.api.domain.trainer.desk.DeskDtos.DeliveryView;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Inbox;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteChange;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteList;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteRequest;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteView;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Overview;
import com.fitcore.api.domain.trainer.desk.DeskDtos.SendRequest;
import com.fitcore.api.domain.trainer.desk.DeskDtos.Series;
import com.fitcore.api.domain.trainer.desk.DeskDtos.SeriesPreview;
import com.fitcore.api.domain.trainer.desk.DeskDtos.SeriesRequest;
import com.fitcore.api.domain.trainer.desk.DeskException.Reason;
import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.global.error.exception.BusinessException;

/** 요청과 응답 예시는 contract.md 의 D1~D5 에 있다. fit.trainer.enabled 가 꺼져 있으면 모든 경로가 404 다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/desk")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Trainer Desk API", description = "회원 전체 일정과 미처리 수업, 반복 수업, 루틴 바로 보내기, 트레이너 메모")
public class DeskController {
    private final DeskOverviewService overview;
    private final DeskSeriesService series;
    private final DeskDeliveryService deliveries;
    private final DeskNoteService notes;

    /** 모든 처리 메서드보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @ExceptionHandler(DeskException.class)
    ResponseEntity<ErrorResponse> handleRefusal(DeskException e) {
        return refusal(e.reason());
    }

    /** 다른 모듈의 거부도 데스크의 코드로 답한다. 화면이 두 가지 코드를 알 필요가 없다. */
    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ErrorResponse> handleModuleRefusal(BusinessException e) {
        return switch (e.getErrorCode().getStatus()) {
            case BAD_REQUEST -> refusal(Reason.INVALID);
            case FORBIDDEN -> refusal(Reason.FORBIDDEN);
            case NOT_FOUND -> refusal(Reason.NOT_FOUND);
            default -> ResponseEntity.status(e.getErrorCode().getStatus()).body(ErrorResponse.of(e.getErrorCode()));
        };
    }

    /** 잠금을 얻지 못했거나 교착의 희생자가 된 쓰기. 트랜잭션이 모두 되돌려져 저장된 것이 없다. */
    @ExceptionHandler({ConcurrencyFailureException.class, QueryTimeoutException.class})
    ResponseEntity<ErrorResponse> handleLockFailure() {
        return refusal(Reason.BUSY);
    }

    private static ResponseEntity<ErrorResponse> refusal(Reason reason) {
        return ResponseEntity.status(reason.status).body(ErrorResponse.builder()
            .status(reason.status.value())
            .error(reason.status.name())
            .code(reason.code())
            .message(reason.message)
            .build());
    }

    // ---- 전체 보기 ----

    @GetMapping
    @Operation(summary = "회원 전체 일정과 미처리 수업", description = "from, to 는 KST 날짜이고 최대 42일입니다. 둘 다 비우면 이번 주입니다.")
    Overview overview(@RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return overview.read(from, to);
    }

    // ---- 반복 수업 ----

    @PostMapping("/links/{linkId}/series/preview")
    @Operation(summary = "반복 수업 미리보기", description = "날짜마다 예약할 수 있는지 알려 줍니다. 저장하지 않습니다.")
    SeriesPreview previewSeries(@PathVariable String linkId, @RequestBody SeriesRequest request) {
        return series.preview(linkId, request);
    }

    @PostMapping("/links/{linkId}/series")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "반복 수업 제안", description = "한 날짜라도 겹치면 하나도 만들지 않습니다. 회원이 수업마다 수락합니다.")
    Series createSeries(@PathVariable String linkId, @RequestBody SeriesRequest request) {
        return series.create(linkId, request);
    }

    // ---- 루틴 보내기 ----

    @PostMapping("/links/{linkId}/deliveries")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "루틴 보내기", description = "회원이 저장해야 회원의 루틴이 됩니다. 제목, 메모, 무게는 보내지 않습니다.")
    DeliveryView send(@PathVariable String linkId, @RequestBody SendRequest request) {
        return deliveries.send(linkId, request);
    }

    @GetMapping("/links/{linkId}/deliveries")
    @Operation(summary = "보낸 루틴 목록")
    DeliveryList sent(@PathVariable String linkId) {
        return deliveries.sent(linkId);
    }

    @PostMapping("/links/{linkId}/deliveries/{id}/withdraw")
    @Operation(summary = "보낸 루틴 회수", description = "회원이 아직 정하지 않은 것만 회수할 수 있습니다.")
    DeliveryView withdraw(@PathVariable String linkId, @PathVariable String id, @RequestBody DecisionRequest request) {
        return deliveries.withdraw(linkId, id, request);
    }

    @GetMapping("/links/{linkId}/deliveries/inbox")
    @Operation(summary = "회원: 받은 루틴", description = "아직 저장하거나 거절하지 않은 것만 줍니다.")
    Inbox inbox(@PathVariable String linkId) {
        return deliveries.inbox(linkId);
    }

    @PostMapping("/links/{linkId}/deliveries/{id}/accept")
    @Operation(summary = "회원: 받은 루틴 저장")
    Accepted accept(@PathVariable String linkId, @PathVariable String id, @RequestBody DecisionRequest request) {
        return deliveries.accept(linkId, id, request);
    }

    @PostMapping("/links/{linkId}/deliveries/{id}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "회원: 받은 루틴 거절")
    void decline(@PathVariable String linkId, @PathVariable String id, @RequestBody DecisionRequest request) {
        deliveries.decline(linkId, id, request);
    }

    // ---- 메모 ----

    @GetMapping("/links/{linkId}/notes")
    @Operation(summary = "트레이너 메모 목록", description = "회원에게는 보이지 않습니다.")
    NoteList notes(@PathVariable String linkId) {
        return notes.list(linkId);
    }

    @PostMapping("/links/{linkId}/notes")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "트레이너 메모 추가")
    NoteView addNote(@PathVariable String linkId, @RequestBody NoteRequest request) {
        return notes.add(linkId, request);
    }

    @PutMapping("/links/{linkId}/notes/{noteId}")
    @Operation(summary = "트레이너 메모 수정")
    NoteView changeNote(@PathVariable String linkId, @PathVariable String noteId, @RequestBody NoteChange request) {
        return notes.change(linkId, noteId, request);
    }

    @DeleteMapping("/links/{linkId}/notes/{noteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "트레이너 메모 삭제")
    void deleteNote(@PathVariable String linkId, @PathVariable String noteId,
                    @RequestParam(required = false) String version) {
        notes.delete(linkId, noteId, version);
    }
}
