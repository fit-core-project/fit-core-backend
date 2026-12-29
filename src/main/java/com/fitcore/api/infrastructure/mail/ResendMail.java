package com.fitcore.api.infrastructure.mail;

import lombok.extern.slf4j.Slf4j;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Resend 의 HTTPS API 로 메일을 보낸다. 키가 없으면 꺼져 있고 어디에도 연결하지 않는다.
 *
 * <p>주소는 고정이고 리다이렉트를 따라가지 않으므로 키가 다른 서버로 나가지 않는다. 키, 받는 사람, 본문, 제공자의 응답은
 * 로그와 예외에 남기지 않는다.
 */
@Slf4j
@Component
public class ResendMail implements TransactionalMail {
    static final String ENDPOINT = "https://api.resend.com/emails";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    /** 헤더에 넣을 값이라 공백과 보이지 않는 문자를 받지 않는다. */
    private static final Pattern API_KEY = Pattern.compile("[\\x21-\\x7E]+");
    /** "이름 <주소>" 또는 주소. */
    private static final Pattern SENDER = Pattern.compile("(?:[^\\p{Cntrl}<>]+<[^\\s@<>]+@[^\\s@<>]+>|[^\\s@<>]+@[^\\s@<>]+)");

    /** 꺼져 있으면 null. */
    private final RestClient client;
    private final String from;

    /** RestClient 는 DEBUG 로그에 본문 객체를 문자열로 남기므로 내용이 나오지 않게 한다. */
    private record Email(String from, List<String> to, String subject, String text) {
        @Override
        public String toString() {
            return "Email[redacted]";
        }
    }

    @Autowired
    public ResendMail(@Value("${app.mail.api-key:}") String apiKey, @Value("${app.mail.from:}") String from) {
        this(apiKey, from, RestClient.builder().requestFactory(requestFactory()));
    }

    ResendMail(String apiKey, String from, RestClient.Builder builder) {
        String key = apiKey.strip();
        this.from = from.strip();
        boolean valid = API_KEY.matcher(key).matches() && SENDER.matcher(this.from).matches();
        this.client = valid ? builder.defaultHeaders(headers -> headers.setBearerAuth(key)).build() : null;
        if (!valid && !(key.isEmpty() && this.from.isEmpty())) {
            log.warn("event=mail_disabled reason=invalid_configuration");
        }
    }

    @Override
    public boolean configured() {
        return client != null;
    }

    @Override
    public void send(Message message) {
        if (client == null) {
            throw new MailDeliveryException("not_configured");
        }
        HttpStatusCode status;
        try {
            status = client.post().uri(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                .body(new Email(from, List.of(message.to()), message.subject(), message.text()))
                .exchange((request, response) -> response.getStatusCode());
        } catch (RestClientException e) {
            throw new MailDeliveryException("connection");
        }
        if (status == null || !status.is2xxSuccessful()) {
            throw new MailDeliveryException("http_" + (status == null ? "none" : status.value()));
        }
    }

    private static JdkClientHttpRequestFactory requestFactory() {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(READ_TIMEOUT);
        return factory;
    }
}
