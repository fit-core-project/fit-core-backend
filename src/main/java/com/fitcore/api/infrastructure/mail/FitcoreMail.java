package com.fitcore.api.infrastructure.mail;

import jakarta.mail.Message;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

/**
 * Amazon SES 로 글자만 있는 메일을 한 사람에게 보낸다. 서버 주소와 암호화 조건은 설정으로 바꿀 수 없다.
 *
 * <p>받는 주소, 제목, 본문, 설정값, 서버 응답은 로그에도 예외에도 남기지 않는다.
 */
@Component("fitcoreMail")
public class FitcoreMail {
    private static final String HOST = "email-smtp.ap-northeast-2.amazonaws.com";
    private static final int PORT = 587;

    private static final int MAX_ADDRESS = 254;
    private static final int MAX_SUBJECT = 150;
    private static final int MAX_TEXT = 10_000;

    private static final String ATOM = "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+";
    private static final String LABEL = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?";
    /** 주소 하나만 맞는다. 표시 이름, 목록, 따옴표, 공백, 줄바꿈은 맞지 않는다. */
    private static final Pattern ADDRESS = Pattern.compile(
        "(?=[^@]{1,64}@)" + ATOM + "(?:\\." + ATOM + ")*@" + LABEL + "(?:\\." + LABEL + ")+");
    private static final Pattern CREDENTIAL = Pattern.compile("[!-~]{1,256}");

    /** SMTP 구현체는 TRACE 에서 주고받은 주소와 본문을 그대로 쓴다. 참조를 놓으면 끈 설정이 사라질 수 있다. */
    private static final Logger WIRE_LOG = Logger.getLogger("org.eclipse.angus.mail");

    private static final Logger SESSION_LOG = Logger.getLogger("jakarta.mail");
    static {
        WIRE_LOG.setLevel(Level.OFF);
        SESSION_LOG.setLevel(Level.OFF);
    }

    private final boolean available;
    private final String from;
    private final JavaMailSender sender;

    /** 값이 잘못돼도 서버는 뜨고 메일만 꺼진다. 그래서 enabled 도 문자열로 받는다. */
    @Autowired
    public FitcoreMail(
        @Value("${app.mail.enabled:false}") String enabled,
        @Value("${app.mail.from:}") String from,
        @Value("${app.mail.smtp-username:}") String username,
        @Value("${app.mail.smtp-password:}") String password) {
        this(enabled, from, username, password, sesSender(username, password));
    }

    FitcoreMail(String enabled, String from, String username, String password, JavaMailSender sender) {
        this.available = "true".equals(enabled) && isAddress(from)
            && CREDENTIAL.matcher(username).matches() && CREDENTIAL.matcher(password).matches();
        this.from = from;
        this.sender = sender;
    }

    /** 켜져 있고 설정이 모두 올바른지. SES 가 로그인을 받아 주는지는 보내 봐야 안다. */
    public boolean available() {
        return available;
    }

    /**
     * SES 가 받을 때까지 기다린다. 다시 시도하지 않는다.
     *
     * @throws RuntimeException 어떤 이유로든 보내지 못했을 때. 이유와 원인은 담지 않는다
     */
    public void send(String to, String subject, String text) {
        if (!available || !isAddress(to) || !isSubject(subject) || !isText(text) || !deliver(to, subject, text)) {
            throw new RuntimeException("Mail could not be sent");
        }
    }

    /** 잡은 예외에는 주소와 서버 응답이 들어 있으므로 버린다. */
    private boolean deliver(String to, String subject, String text) {
        try {
            MimeMessage message = sender.createMimeMessage();
            message.setFrom(new InternetAddress(from, true));
            message.setRecipient(Message.RecipientType.TO, new InternetAddress(to, true));
            message.setSubject(subject, StandardCharsets.UTF_8.name());
            message.setText(text, StandardCharsets.UTF_8.name());
            sender.send(message);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static JavaMailSenderImpl sesSender(String username, String password) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(HOST);
        sender.setPort(PORT);
        sender.setUsername(username);
        sender.setPassword(password);

        Properties smtp = sender.getJavaMailProperties();
        smtp.setProperty("mail.smtp.auth", "true");
        smtp.setProperty("mail.smtp.starttls.enable", "true");
        // 서버가 STARTTLS 를 내놓지 않으면 평문으로 로그인하지 않고 끊는다.
        smtp.setProperty("mail.smtp.starttls.required", "true");
        smtp.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        smtp.setProperty("mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2");
        // 기본값은 무한정 기다린다.
        smtp.setProperty("mail.smtp.connectiontimeout", "5000");
        smtp.setProperty("mail.smtp.timeout", "10000");
        smtp.setProperty("mail.smtp.writetimeout", "10000");
        return sender;
    }

    /** 샌드박스와 탈퇴 계정의 주소는 .invalid 로 끝난다. 그 주소로는 밖으로 내보내지 않는다. */
    private static boolean isAddress(String value) {
        return value != null && value.length() <= MAX_ADDRESS && ADDRESS.matcher(value).matches()
            && !value.toLowerCase(Locale.ROOT).endsWith(".invalid");
    }

    private static boolean isSubject(String value) {
        return value != null && !value.isBlank() && value.length() <= MAX_SUBJECT
            && value.chars().noneMatch(FitcoreMail::isControl);
    }

    private static boolean isText(String value) {
        return value != null && !value.isBlank() && value.length() <= MAX_TEXT
            && value.chars().noneMatch(c -> isControl(c) && c != '\n' && c != '\r' && c != '\t');
    }

    private static boolean isControl(int c) {
        int type = Character.getType(c);
        return Character.isISOControl(c) || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
    }
}
