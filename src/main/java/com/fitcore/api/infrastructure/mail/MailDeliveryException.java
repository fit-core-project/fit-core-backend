package com.fitcore.api.infrastructure.mail;

import lombok.Getter;

/** 메일을 보내지 못했다. 주소, 본문, 제공자의 응답은 담지 않는다. 원인 예외의 문구에도 들어 있을 수 있어 잇지 않는다. */
@Getter
public class MailDeliveryException extends RuntimeException {
    /** 로그에 그대로 남겨도 되는 짧은 이유. */
    private final String reason;

    MailDeliveryException(String reason) {
        super("Mail was not accepted: " + reason);
        this.reason = reason;
    }
}
