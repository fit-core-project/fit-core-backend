package com.fitcore.api.global.auth.email;

import lombok.RequiredArgsConstructor;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.account.OwnerLinkService;
import com.fitcore.api.global.common.util.NetworkUtil;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/** 이메일 가입·로그인·재설정은 로그인 없이, 연결은 로그인한 뒤에 부른다. 계약은 CONTRACT29.md 에 있다. */
@RestController
@RequestMapping(value = "/api/v1/auth/email")
@RequiredArgsConstructor
class EmailAuthController {
    private static final int MAX_NAME_LENGTH = 50;
    /** user_profiles.created_ip 의 길이 */
    private static final int MAX_CLIENT_LENGTH = 255;

    private final EmailAuthService emailAuth;
    private final OwnerLinkService links;

    /** Spring MVC 는 DEBUG 로그에 요청 본문 객체를 문자열로 남긴다. 비밀번호와 코드가 나오지 않게 한다. */
    record EmailRequest(String email) {
        @Override
        public String toString() {
            return "EmailRequest[redacted]";
        }
    }

    record LoginRequest(String email, String password) {
        @Override
        public String toString() {
            return "LoginRequest[redacted]";
        }
    }

    record SignupRequest(String challengeId, String code, String password, String invitationCode, String name) {
        @Override
        public String toString() {
            return "SignupRequest[redacted]";
        }
    }

    record PasswordRequest(String challengeId, String code, String password) {
        @Override
        public String toString() {
            return "PasswordRequest[redacted]";
        }
    }

    /** 응답 본문도 DEBUG 로그에 남는다. */
    record LoginCode(String loginCode) {
        @Override
        public String toString() {
            return "LoginCode[redacted]";
        }
    }

    record LinkedEmail(String email) {
        @Override
        public String toString() {
            return "LinkedEmail[redacted]";
        }
    }

    /** 시간은 초 단위 */
    record Challenge(String challengeId, long expiresIn, long resendAfter) {
        private Challenge(String challengeId) {
            this(challengeId, EmailChallengeStore.VALID_FOR.toSeconds(), EmailAuthLimiter.RESEND_AFTER.toSeconds());
        }
    }

    @PostMapping(value = "/signup/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Challenge startSignup(@RequestBody EmailRequest body, HttpServletRequest request) {
        return new Challenge(emailAuth.startSignup(body.email(), client(request)));
    }

    @PostMapping(value = "/signup/complete", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    LoginCode completeSignup(@RequestBody SignupRequest body, HttpServletRequest request) {
        return new LoginCode(emailAuth.completeSignup(body.challengeId(), body.code(), body.password(),
            body.invitationCode(), name(body.name()), client(request)));
    }

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    LoginCode login(@RequestBody LoginRequest body, HttpServletRequest request) {
        return new LoginCode(emailAuth.login(body.email(), body.password(), client(request)));
    }

    @PostMapping(value = "/password/forgot", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Challenge startReset(@RequestBody EmailRequest body, HttpServletRequest request) {
        return new Challenge(emailAuth.startReset(body.email(), client(request)));
    }

    @PostMapping(value = "/password/reset", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reset(@RequestBody PasswordRequest body, HttpServletRequest request) {
        emailAuth.reset(body.challengeId(), body.code(), body.password(), client(request));
    }

    @GetMapping("/link")
    LinkedEmail linkedEmail(Authentication authentication) {
        return new LinkedEmail(links.linkedEmail(authentication).orElse(null));
    }

    @PostMapping(value = "/link/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Challenge startLink(Authentication authentication, @RequestBody EmailRequest body, HttpServletRequest request) {
        return new Challenge(emailAuth.startLink(authentication, body.email(), client(request)));
    }

    @PostMapping(value = "/link/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void confirmLink(Authentication authentication, @RequestBody PasswordRequest body) {
        emailAuth.confirmLink(authentication, body.challengeId(), body.code(), body.password());
    }

    @DeleteMapping("/link")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlink(Authentication authentication) {
        links.unlinkEmail(authentication);
    }

    static String client(HttpServletRequest request) {
        String client = NetworkUtil.getClientIp(request);
        return client == null ? "" : client.substring(0, Math.min(client.length(), MAX_CLIENT_LENGTH));
    }

    private static String name(String raw) {
        String name = raw == null ? "" : raw.strip();
        if (name.length() > MAX_NAME_LENGTH || name.chars().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        }
        return name.isEmpty() ? null : name;
    }
}
