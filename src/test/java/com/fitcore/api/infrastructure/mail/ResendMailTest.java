package com.fitcore.api.infrastructure.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fitcore.api.infrastructure.mail.TransactionalMail.Message;

/** 요청을 가로채므로 어디에도 연결하지 않는다. 키와 주소는 합성 값이다. */
@ExtendWith(OutputCaptureExtension.class)
class ResendMailTest {
    private static final String KEY = "synthetic-key-0001";
    private static final String FROM = "FitCore <no-reply@fitcore.test>";
    private static final Message MESSAGE = new Message("person@fitcore.test", "제목", "확인 코드: ABCD-2345");

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    @Test
    void oneMailIsPostedToTheProviderWithTheKeyInTheHeader() {
        server.expect(requestTo("https://api.resend.com/emails")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", "Bearer " + KEY))
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""
                {"from": "FitCore <no-reply@fitcore.test>", "to": ["person@fitcore.test"], "subject": "제목",
                 "text": "확인 코드: ABCD-2345"}"""))
            .andRespond(withSuccess("{\"id\":\"synthetic\"}", MediaType.APPLICATION_JSON));
        ResendMail mail = new ResendMail(" " + KEY + "\n", FROM, builder);
        assertThat(mail.configured()).isTrue();
        mail.send(MESSAGE);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 401, 422, 429, 500})
    void aRefusalIsReportedByItsStatusOnlyAndNotRetried(int status) {
        server.expect(requestTo(ResendMail.ENDPOINT)).andRespond(
            withStatus(HttpStatus.valueOf(status)).body("person@fitcore.test " + KEY)
                .header("Location", "https://elsewhere.example.test"));
        assertFailure("http_" + status);
    }

    @Test
    void aBrokenConnectionIsReportedWithoutDetails() {
        server.expect(requestTo(ResendMail.ENDPOINT)).andRespond(withException(new IOException("person@fitcore.test")));
        assertFailure("connection");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"'' | ''", "synthetic-key | ''", "'' | no-reply@fitcore.test",
        "synthetic key | no-reply@fitcore.test", "synthetic-key | FitCore", "synthetic-key | a@b.test>, <c@d.test"})
    void anIncompleteOrMalformedConfigurationKeepsMailOff(String key, String from) {
        ResendMail mail = new ResendMail(key, from, builder);
        assertThat(mail.configured()).isFalse();
        assertThatThrownBy(() -> mail.send(MESSAGE)).isInstanceOf(MailDeliveryException.class);
        server.verify();
    }

    @Test
    void theKeyTheAddressAndTheTextAreNotLoggedEvenAtDebugLevel(CapturedOutput output) {
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        List<String> loggers = List.of("org.springframework.web", "com.fitcore");
        server.expect(requestTo(ResendMail.ENDPOINT)).andRespond(withStatus(HttpStatus.BAD_REQUEST).body(KEY));
        loggers.forEach(name -> logging.setLogLevel(name, LogLevel.DEBUG));
        try {
            assertFailure("http_400");
            new ResendMail(KEY, "not an address", builder);
        } finally {
            loggers.forEach(name -> logging.setLogLevel(name, null));
        }
        assertThat(output.getAll()).contains("event=mail_disabled")
            .doesNotContain(KEY, MESSAGE.to(), MESSAGE.text(), "ABCD-2345", "not an address");
        assertThat(MESSAGE.toString()).doesNotContain(MESSAGE.to(), "ABCD");
    }

    private void assertFailure(String reason) {
        assertThatThrownBy(() -> new ResendMail(KEY, FROM, builder).send(MESSAGE))
            .isInstanceOfSatisfying(MailDeliveryException.class, e -> {
                assertThat(e.getReason()).isEqualTo(reason);
                assertThat(e.toString()).doesNotContain(KEY, MESSAGE.to());
                assertThat(e.getCause()).isNull();
            });
        server.verify();
    }
}
