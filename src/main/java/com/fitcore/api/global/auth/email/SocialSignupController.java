package com.fitcore.api.global.auth.email;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 초대 코드로 소셜 가입을 시작한다. 결과는 소셜 로그인과 같은 프론트 주소로 돌아간다. 계약은 CONTRACT29.md 에 있다. */
@RestController
@RequestMapping("/api/v1/auth/email/social-signup")
@RequiredArgsConstructor
class SocialSignupController {
    private static final Set<String> PROVIDERS = Set.of("google", "kakao", "naver");
    private static final String TICKET = "ticket";

    private final SocialSignups signups;
    private final EmailAuthLimiter limiter;

    record InvitationRequest(String invitationCode) {
        @Override
        public String toString() {
            return "InvitationRequest[redacted]";
        }
    }

    record TicketResponse(String ticket) {
        @Override
        public String toString() {
            return "TicketResponse[redacted]";
        }
    }

    @PostMapping(value = "/{provider}/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    TicketResponse start(
        @PathVariable String provider, @RequestBody InvitationRequest body, HttpServletRequest request) {
        limiter.activation(EmailAuthController.client(request));
        if (!PROVIDERS.contains(provider)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        return new TicketResponse(signups.issue(provider, body.invitationCode()));
    }

    /**
     * 최상위 폼 제출로만 부른다. 티켓을 확인하기 전에는 세션도 만들지 않는다. 다른 사이트가 자기 초대를 방문자의 브라우저로
     * 열게 하는 요청은 허용하지 않은 Origin 이라 CORS 필터가 먼저 403 으로 끊는다.
     */
    @PostMapping(value = "/open", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<Void> open(HttpServletRequest request) {
        String[] values = request.getParameterValues(TICKET);
        // 주소에 실린 티켓은 접근 로그에 남으므로 받지 않는다.
        boolean singleField = request.getQueryString() == null && request.getParameterMap().size() == 1
            && values != null && values.length == 1;
        SocialSignups.Opened opened =
            signups.open(singleField ? values[0] : null).orElseThrow(EmailAuthException::ticketInvalid);
        SocialSignupSession.start(request.getSession(), opened.marker());
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .location(URI.create(request.getContextPath() + "/oauth2/authorization/" + opened.provider()))
            .build();
    }
}
