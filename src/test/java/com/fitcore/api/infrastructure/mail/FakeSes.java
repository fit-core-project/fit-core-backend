package com.fitcore.api.infrastructure.mail;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import com.fitcore.api.infrastructure.mail.TransactionalMail.Message;

/** SES 가 받을 메일을 붙잡는다. {@link FitcoreMail} 은 실제 것을 쓰고 연결하는 부분만 대신하므로 밖으로 나가는 것은 없다. */
public final class FakeSes extends JavaMailSenderImpl {
    public static final String USERNAME = "synthetic-ses-username";
    public static final String PASSWORD = "synthetic-ses-password";
    private static final String FROM = "sender@fitcore.test";

    private final BlockingQueue<Message> arrived = new LinkedBlockingQueue<>();
    private final AtomicInteger attempts = new AtomicInteger();
    /** 켜면 받는 주소, 본문, 로그인 정보가 모두 들어 있는 응답으로 거절한다. */
    public volatile boolean refusing;

    /** @param enabled APP_MAIL_ENABLED 의 값. 나머지 설정은 모두 올바르다 */
    public FitcoreMail mail(String enabled) {
        return new FitcoreMail(enabled, FROM, USERNAME, PASSWORD, this);
    }

    /** 다음에 도착한 메일. 거절한 메일도 나온다. 메일은 뒤에서 보내므로 기다린다. */
    public Message next() throws InterruptedException {
        Message message = arrived.poll(10, TimeUnit.SECONDS);
        assertThat(message).as("mail").isNotNull();
        return message;
    }

    public int attempts() {
        return attempts.get();
    }

    public void reset() {
        refusing = false;
        arrived.clear();
        attempts.set(0);
    }

    @Override
    protected void doSend(MimeMessage[] messages, Object[] originals) {
        for (MimeMessage message : messages) {
            attempts.incrementAndGet();
            Message received = read(message);
            arrived.add(received);
            if (refusing) {
                String reply = "550 " + received.to() + " " + received.text() + " " + USERNAME + " " + PASSWORD;
                throw new MailSendException(reply, new IllegalStateException(reply));
            }
        }
    }

    private static Message read(MimeMessage message) {
        try {
            assertThat(message.getAllRecipients()).hasSize(1);
            return new Message(
                message.getAllRecipients()[0].toString(), message.getSubject(), (String) message.getContent());
        } catch (MessagingException | IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
