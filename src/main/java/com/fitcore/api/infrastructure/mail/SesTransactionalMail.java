package com.fitcore.api.infrastructure.mail;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

/**
 * 이메일 가입, 재설정, 연결 메일을 {@link FitcoreMail} 로 보낸다. 다른 발송 수단은 없어서 SES 가 꺼져 있으면 보내지 않는다.
 * 보낼 수 있는지는 {@link EmailStatusController} 가 알리는 값과 같다.
 */
@Component
@RequiredArgsConstructor
class SesTransactionalMail implements TransactionalMail {
    private final FitcoreMail ses;

    @Override
    public boolean configured() {
        return ses.available();
    }

    @Override
    public void send(Message message) {
        if (!ses.available()) {
            throw new MailDeliveryException("not_configured");
        }
        try {
            ses.send(message.to(), message.subject(), message.text());
        } catch (RuntimeException e) {
            throw new MailDeliveryException("not_accepted");
        }
    }
}
