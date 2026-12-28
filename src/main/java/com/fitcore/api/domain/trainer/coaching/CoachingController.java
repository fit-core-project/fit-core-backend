package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import jakarta.validation.Valid;

import java.time.LocalDate;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CheckInRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CheckInView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CommentRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CommentView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.DecisionRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.NoticeList;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleBoard;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ScheduleView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ThreadView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.WeeklyReport;

/** 플래그가 꺼져 있으면 빈이 등록되지 않아 모든 경로가 404 다. */
@RestController
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
@RequestMapping("/api/trainer/coaching")
public class CoachingController {
    private final CoachingCommentService comments;
    private final CoachingScheduleService schedules;
    private final CoachingNoticeService notices;
    private final CoachingReportService reports;

    @GetMapping("/links/{linkId}/threads")
    public ResponseEntity<List<ThreadView>> threads(@PathVariable String linkId) {
        return body(HttpStatus.OK, comments.threads(linkId));
    }

    @GetMapping("/links/{linkId}/shares/{shareId}/comments")
    public ResponseEntity<List<CommentView>> comments(@PathVariable String linkId, @PathVariable String shareId) {
        return body(HttpStatus.OK, comments.list(linkId, shareId));
    }

    @PostMapping("/links/{linkId}/shares/{shareId}/comments")
    public ResponseEntity<CommentView> addComment(
        @PathVariable String linkId, @PathVariable String shareId, @Valid @RequestBody CommentRequest request
    ) {
        return body(HttpStatus.CREATED, comments.add(linkId, shareId, request));
    }

    @DeleteMapping("/links/{linkId}/shares/{shareId}/comments/{commentId}")
    public ResponseEntity<Void> deleteComment(
        @PathVariable String linkId, @PathVariable String shareId, @PathVariable String commentId
    ) {
        comments.delete(linkId, shareId, commentId);
        return empty();
    }

    @GetMapping("/links/{linkId}/schedules")
    public ResponseEntity<ScheduleBoard> schedules(@PathVariable String linkId) {
        return body(HttpStatus.OK, schedules.board(linkId));
    }

    @PostMapping("/links/{linkId}/schedules")
    public ResponseEntity<ScheduleView> propose(@PathVariable String linkId, @Valid @RequestBody ScheduleRequest request) {
        return body(HttpStatus.CREATED, schedules.propose(linkId, request));
    }

    @PostMapping("/links/{linkId}/schedules/{scheduleId}/decision")
    public ResponseEntity<ScheduleView> decide(
        @PathVariable String linkId, @PathVariable String scheduleId, @Valid @RequestBody DecisionRequest request
    ) {
        return body(HttpStatus.OK, schedules.decide(linkId, scheduleId, request));
    }

    @GetMapping("/notices")
    public ResponseEntity<NoticeList> notices() {
        return body(HttpStatus.OK, notices.list());
    }

    @PostMapping("/notices/{noticeId}/read")
    public ResponseEntity<Void> readNotice(@PathVariable String noticeId) {
        notices.markRead(noticeId);
        return empty();
    }

    @GetMapping("/me/weekly-reports")
    public ResponseEntity<List<WeeklyReport>> weeklyReports(@RequestParam(defaultValue = "8") int weeks) {
        return body(HttpStatus.OK, reports.weeklyReports(weeks));
    }

    @GetMapping("/me/check-ins")
    public ResponseEntity<List<CheckInView>> checkIns() {
        return body(HttpStatus.OK, reports.checkIns());
    }

    @PutMapping("/me/check-ins/{date}")
    public ResponseEntity<CheckInView> saveCheckIn(
        @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
        @Valid @RequestBody CheckInRequest request
    ) {
        return body(HttpStatus.OK, reports.saveCheckIn(date, request));
    }

    @DeleteMapping("/me/check-ins/{date}")
    public ResponseEntity<Void> deleteCheckIn(
        @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date
    ) {
        reports.deleteCheckIns(date);
        return empty();
    }

    @DeleteMapping("/me/check-ins")
    public ResponseEntity<Void> deleteAllCheckIns() {
        reports.deleteCheckIns(null);
        return empty();
    }

    private static <T> ResponseEntity<T> body(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<Void> empty() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
