package com.fitcore.api.domain.trainer.challenge;

import lombok.RequiredArgsConstructor;

import jakarta.validation.Valid;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.response.ErrorResponse;
import com.fitcore.api.global.common.util.SecurityUtils;

@RestController
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
@RequestMapping("/api/trainer/challenges/{linkId}")
public class ChallengeController {
    static final int WRITES_PER_MINUTE = 20;

    private final ChallengeService challengeService;
    private final SecurityUtils securityUtils;
    private final ChallengeRateLimiter writes = new ChallengeRateLimiter(WRITES_PER_MINUTE, Clock.systemUTC());

    @GetMapping
    public ResponseEntity<ChallengeBoardResponse> board(@PathVariable String linkId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(challengeService.board(securityUtils.getCurrentUserId(), linkId));
    }

    @PostMapping("/participation")
    public ResponseEntity<Void> join(@PathVariable String linkId, @Valid @RequestBody ChallengeRequests.Join request) {
        challengeService.join(writer(), linkId, request);
        return noContent();
    }

    @PutMapping("/participation")
    public ResponseEntity<Void> update(@PathVariable String linkId,
                                       @Valid @RequestBody ChallengeRequests.Profile request) {
        challengeService.update(writer(), linkId, request);
        return noContent();
    }

    // 철회 두 가지는 제한에 걸려 막히지 않도록 횟수를 세지 않는다.
    @DeleteMapping("/participation")
    public ResponseEntity<Void> leave(@PathVariable String linkId) {
        challengeService.leave(securityUtils.getCurrentUserId(), linkId);
        return noContent();
    }

    @DeleteMapping("/delta-consent")
    public ResponseEntity<Void> stopDelta(@PathVariable String linkId) {
        challengeService.stopDelta(securityUtils.getCurrentUserId(), linkId);
        return noContent();
    }

    @PutMapping("/delta-consent")
    public ResponseEntity<Void> shareDelta(@PathVariable String linkId,
                                           @Valid @RequestBody ChallengeRequests.Consent request) {
        challengeService.shareDelta(writer(), linkId, request);
        return noContent();
    }

    @PostMapping("/reports")
    public ResponseEntity<Void> report(@PathVariable String linkId,
                                       @Valid @RequestBody ChallengeRequests.Report request) {
        challengeService.report(writer(), linkId, request.entryId());
        return noContent();
    }

    @ExceptionHandler(ChallengeException.class)
    ResponseEntity<ErrorResponse> handleChallengeException(ChallengeException e) {
        var response = ResponseEntity.status(e.getStatus()).cacheControl(CacheControl.noStore());
        if (e.getRetryAfterSeconds() > 0) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()));
        }
        return response.body(ErrorResponse.builder()
            .status(e.getStatus().value())
            .error(e.getStatus().name())
            .code(e.getCode())
            .message(e.getMessage())
            .build());
    }

    private String writer() {
        String userId = securityUtils.getCurrentUserId();
        writes.check(userId);
        return userId;
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
