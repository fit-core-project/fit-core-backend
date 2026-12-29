package com.fitcore.api.infrastructure.mail;

import jakarta.mail.Message;
import jakarta.mail.Header;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 실제 서버에는 연결하지 않는다. 보내기 직전의 메일을 붙잡아 확인한다. */
@ExtendWith(OutputCaptureExtension.class)
class FitcoreMailTest {
    private static final String FROM = "sender@fitcore.test";
    private static final String TO = "member@fitcore.test";
    private static final String USERNAME = "synthetic-username";
    private static final String PASSWORD = "synthetic-password";
    private static final String SUBJECT = "[Fit Core] 이메일 인증 코드";
    private static final String TEXT = "인증 코드: 482913\n10분 안에 입력해 주세요.\n";

    private final CapturingSender sender = new CapturingSender();
    private final FitcoreMail mail = new FitcoreMail("true", FROM, USERNAME, PASSWORD, sender);

    @Test
    void sendsOneKoreanPlainTextMessageToOneRecipient() throws Exception {
        assertThat(mail.available()).isTrue();

        mail.send(TO, SUBJECT, TEXT);

        assertThat(sender.sent).hasSize(1);
        MimeMessage message = sender.sent.getFirst();
        assertThat(message.getFrom()).containsExactly(new InternetAddress(FROM));
        assertThat(message.getAllRecipients()).containsExactly(new InternetAddress(TO));
        assertThat(message.getRecipients(Message.RecipientType.TO)).hasSize(1);
        assertThat(message.getSubject()).isEqualTo(SUBJECT);
        assertThat(message.getContent()).isEqualTo(TEXT);
        assertThat(message.getDataHandler().getContentType()).isEqualTo("text/plain; charset=UTF-8");
    }

    @Test
    void lineBreaksInTheTextNeverBecomeHeaders() throws Exception {
        String text = "482913\r\nBcc: other@fitcore.test\r\n\r\n.\r\nRCPT TO:<other@fitcore.test>";

        mail.send(TO, SUBJECT, text);

        MimeMessage message = sender.sent.getFirst();
        assertThat(Collections.list(message.getAllHeaders())).extracting(Header::getName)
            .containsOnlyOnce("From", "To", "Subject").doesNotContain("Bcc", "Cc");
        assertThat(message.getAllRecipients()).containsExactly(new InternetAddress(TO));
        assertThat(message.getContent()).isEqualTo(text);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
        " ", "member", "@fitcore.test", "member@", "member@localhost", "a..b@fitcore.test", ".a@fitcore.test",
        "member@fitcore.test\r\nBcc: other@fitcore.test", "member@fitcore.test\n", "\rmember@fitcore.test",
        "member@fitcore.test%0d%0aBcc:other@fitcore.test", "member@fitcore.test\u0000", "member@fitcore.test\u0085",
        "member@fitcore.test\u2028Bcc: other@fitcore.test", " member@fitcore.test", "mem ber@fitcore.test",
        "member@fitcore.test,other@fitcore.test", "member@fitcore.test;other@fitcore.test",
        "member@fitcore.test other@fitcore.test", "Member <member@fitcore.test>", "<member@fitcore.test>",
        "group:member@fitcore.test;", "\"member\"@fitcore.test", "member(comment)@fitcore.test",
        "회원@fitcore.test", "member@핏코어.test", "member@-fitcore.test", "member@fitcore..test",
        "sandbox+1@sandbox.fitcore.invalid", "withdrawn+1@withdrawn.fitcore.INVALID"})
    void refusesAnythingButOneDeliverableAddress(String to) {
        assertRefused(mail, to, SUBJECT, TEXT);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void refusesAddressesThatAreTooLong() {
        String domain = "@" + "d".repeat(60) + ".test";
        mail.send("a".repeat(64) + domain, SUBJECT, TEXT);
        assertThat(sender.sent).hasSize(1);

        assertRefused(mail, "a".repeat(65) + domain, SUBJECT, TEXT);
        assertRefused(mail, "a@" + "d.".repeat(130) + "test", SUBJECT, TEXT);
        assertThat(sender.sent).hasSize(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
        " ", "인증\r\nBcc: other@fitcore.test", "code\r\nBcc: other@fitcore.test", "code\nX-Injected: 1", "code\r",
        "code\r\n\r\nbody", "code\u0000", "code\tcode", "code\u0085Bcc: a", "code\u2028Bcc: a", "code\u2029Bcc: a"})
    void refusesSubjectsThatCouldAddHeaders(String subject) {
        assertRefused(mail, TO, subject, TEXT);
        assertThat(sender.sent).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \n", "code\u0000", "code\u001b[31m", "code\u0008"})
    void refusesEmptyTextAndControlCharacters(String text) {
        assertRefused(mail, TO, SUBJECT, text);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void refusesSubjectsAndTextsThatAreTooLong() {
        mail.send(TO, "가".repeat(150), "가".repeat(10_000));
        assertThat(sender.sent).hasSize(1);

        assertRefused(mail, TO, "가".repeat(151), TEXT);
        assertRefused(mail, TO, SUBJECT, "가".repeat(10_001));
        assertThat(sender.sent).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "false", "TRUE", "1", "yes", "on", " true", "malformed"})
    void onlyTheExactFlagSwitchesMailOn(String enabled) {
        assertOff(new FitcoreMail(enabled, FROM, USERNAME, PASSWORD, sender));
    }

    @ParameterizedTest
    @CsvSource({
        "'', user, password", "sender@fitcore.test, '', password", "sender@fitcore.test, user, ''",
        "sender, user, password", "'a@fitcore.test,b@fitcore.test', user, password",
        "'Fit Core <sender@fitcore.test>', user, password", "sender@fitcore.invalid, user, password",
        "sender@fitcore.test, 'us er', password", "sender@fitcore.test, user, 'pass word'"})
    void missingOrMalformedSettingsLeaveMailOff(String from, String username, String password) {
        assertOff(new FitcoreMail("true", from, username, password, sender));
    }

    @Test
    void lineBreaksInSettingsLeaveMailOff() {
        assertOff(new FitcoreMail("true", FROM + "\r\nBcc: other@fitcore.test", USERNAME, PASSWORD, sender));
        assertOff(new FitcoreMail("true", FROM, USERNAME + "\n", PASSWORD, sender));
        assertOff(new FitcoreMail("true", FROM, USERNAME, PASSWORD + "\r\n", sender));
    }

    static Stream<RuntimeException> deliveryFailures() {
        String reply = "550 " + TO + " rejected for " + USERNAME + " " + PASSWORD + " " + TEXT;
        return Stream.of(new MailSendException(reply, new IllegalStateException(reply)), new IllegalStateException(reply));
    }

    @ParameterizedTest
    @MethodSource("deliveryFailures")
    void deliveryFailuresLookLikeEveryOtherRefusal(RuntimeException failure) {
        sender.failure = failure;
        assertRefused(mail, TO, SUBJECT, TEXT);
        assertThat(sender.attempts).as("No retry").isEqualTo(1);
    }

    @Test
    void neverLogsOrPrintsAnything(CapturedOutput output) {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Level before = root.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        root.addAppender(events);
        root.setLevel(Level.TRACE);
        int printed = output.getAll().length();
        try {
            mail.send(TO, SUBJECT, TEXT);
            assertRefused(mail, TO + "\r\nBcc: other@fitcore.test", SUBJECT, TEXT);
            sender.failure = new MailSendException("550 " + TO);
            assertRefused(mail, TO, SUBJECT, TEXT);
        } finally {
            root.setLevel(before);
            root.detachAppender(events);
        }
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage).isEmpty();
        assertThat(output.getAll().substring(printed)).isEmpty();
    }

    /** 구현체는 이 로거들에 주고받은 내용을 쓴다. */
    @ParameterizedTest
    @ValueSource(strings = {"org.eclipse.angus.mail.smtp", "org.eclipse.angus.mail.smtp.protocol",
        "org.eclipse.angus.mail.util"})
    void theSmtpImplementationCannotLogTheConversation(String logger) {
        assertThat(java.util.logging.Logger.getLogger(logger).isLoggable(java.util.logging.Level.SEVERE)).isFalse();
    }

    @Test
    void usesOnlyTheFixedSesEndpointWithRequiredVerifiedTls() {
        JavaMailSenderImpl ses = FitcoreMail.sesSender(USERNAME, PASSWORD);

        assertThat(ses.getHost()).isEqualTo("email-smtp.ap-northeast-2.amazonaws.com");
        assertThat(ses.getPort()).isEqualTo(587);
        assertThat(ses.getUsername()).isEqualTo(USERNAME);
        assertThat(ses.getPassword()).isEqualTo(PASSWORD);
        // 정확히 이것뿐이다. ssl.trust, socketFactory, debug 처럼 확인을 끄거나 내용을 드러내는 설정이 없다.
        assertThat(ses.getJavaMailProperties()).containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
            "mail.smtp.auth", "true",
            "mail.smtp.starttls.enable", "true",
            "mail.smtp.starttls.required", "true",
            "mail.smtp.ssl.checkserveridentity", "true",
            "mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2",
            "mail.smtp.connectiontimeout", "5000",
            "mail.smtp.timeout", "10000",
            "mail.smtp.writetimeout", "10000"));
    }

    private void assertOff(FitcoreMail off) {
        assertThat(off.available()).isFalse();
        assertRefused(off, TO, SUBJECT, TEXT);
        assertThat(sender.attempts).isZero();
    }

    private static void assertRefused(FitcoreMail mail, String to, String subject, String text) {
        Throwable thrown = catchThrowable(() -> mail.send(to, subject, text));
        assertThat(thrown).isExactlyInstanceOf(RuntimeException.class).hasMessage("Mail could not be sent")
            .hasNoCause().hasNoSuppressedExceptions();
    }

    private static final class CapturingSender extends JavaMailSenderImpl {
        private final List<MimeMessage> sent = new ArrayList<>();
        private RuntimeException failure;
        private int attempts;

        @Override
        protected void doSend(MimeMessage[] messages, Object[] originals) {
            attempts++;
            if (failure != null) {
                throw failure;
            }
            sent.addAll(List.of(messages));
        }
    }
}
