package com.fitcore.api.infrastructure.mail;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 로그인 전 화면이 이메일 가입을 보여 줄지 정할 때 쓴다. 꺼진 이유는 알리지 않는다. */
@RestController
@RequiredArgsConstructor
public class EmailStatusController {
    private final FitcoreMail mail;

    public record EmailStatus(boolean available) {
    }

    @GetMapping("/api/v1/auth/email/status")
    public EmailStatus status() {
        return new EmailStatus(mail.available());
    }
}
