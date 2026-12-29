package com.fitcore.api.infrastructure.mail;

/** 한 사람에게 보내는 안내 메일. 광고나 여러 명에게 보내는 메일에는 쓰지 않는다. */
public interface TransactionalMail {

    /** 보낼 수 있게 설정돼 있는지. 실제로 보내 보지는 않는다. */
    boolean configured();

    /** 한 번만 보내 본다. 실패하면 {@link MailDeliveryException}. */
    void send(Message message);

    /** 본문에 확인 코드가 있을 수 있어 문자열로 바꿔도 내용이 나오지 않는다. */
    record Message(String to, String subject, String text) {
        @Override
        public String toString() {
            return "Message[redacted]";
        }
    }
}
