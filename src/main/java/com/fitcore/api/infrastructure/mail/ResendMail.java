package com.fitcore.api.infrastructure.mail;

import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * 더는 쓰지 않는다. 메일은 {@link SesTransactionalMail} 로만 나간다. 빈이 아니고 키 설정도 읽지 않으며 만드는 곳은 테스트뿐이라
 * 서버는 Resend 에 연결하지 않는다. 다시 빈으로 만들지 말고 지운다.
 */
@Slf4j
class ResendMail implements TransactionalMail {
    static final String ENDPOINT = "https://api.resend.com/emails";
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
}
