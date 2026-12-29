package com.fitcore.api.infrastructure.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.infrastructure.mail.TransactionalMail.Message;

/** 어디에도 연결하지 않는다. 주소와 로그인 정보는 합성 값이다. */
class SesTransactionalMailTest {
    private static final Message MESSAGE = new Message("person@fitcore.test", "제목", "확인 코드: ABCD-2345\n");

    private final FakeSes ses = new FakeSes();

    @Test
    void oneMailIsHandedToSesAsItIs() throws Exception {
        TransactionalMail mail = new SesTransactionalMail(ses.mail("true"));
        assertThat(mail.configured()).isTrue();
        mail.send(MESSAGE);
        assertThat(ses.next()).isEqualTo(MESSAGE);
        assertThat(ses.attempts()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "false", "malformed"})
    void whileSesIsOffNothingIsSentAnyOtherWay(String enabled) {
        TransactionalMail mail = new SesTransactionalMail(ses.mail(enabled));
        assertThat(mail.configured()).isFalse();
        assertFailure(mail, MESSAGE, "not_configured");
        assertThat(ses.attempts()).isZero();
    }

    @Test
    void aRefusalIsReportedWithoutDetailsAndNotRetried() {
        TransactionalMail mail = new SesTransactionalMail(ses.mail("true"));
        assertFailure(mail, new Message("sandbox+1@sandbox.fitcore.invalid", "제목", "본문"), "not_accepted");
        assertThat(ses.attempts()).isZero();

        ses.refusing = true;
        assertFailure(mail, MESSAGE, "not_accepted");
        assertThat(ses.attempts()).isEqualTo(1);
    }

    @Test
    void aMessageDoesNotShowItsContentAsText() {
        assertThat(MESSAGE.toString()).doesNotContain(MESSAGE.to(), MESSAGE.subject(), "ABCD");
    }

    private static void assertFailure(TransactionalMail mail, Message message, String reason) {
        assertThatThrownBy(() -> mail.send(message)).isInstanceOfSatisfying(MailDeliveryException.class, e -> {
            assertThat(e.getReason()).isEqualTo(reason);
            assertThat(e.toString()).doesNotContain(message.to(), message.text(), FakeSes.USERNAME, FakeSes.PASSWORD);
            assertThat(e).hasNoCause().hasNoSuppressedExceptions();
        });
    }
}
