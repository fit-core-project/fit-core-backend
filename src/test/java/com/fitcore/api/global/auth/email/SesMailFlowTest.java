package com.fitcore.api.global.auth.email;

import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.FORGOT;
import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.LINK;
import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.NEW_PASSWORD;
import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.PASSWORD;
import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.SIGNUP;
import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.codeIn;
import static com.fitcore.api.global.auth.email.EmailAuthTestSupport.newEmail;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.bean.override.convention.TestBean;

import com.fitcore.api.global.auth.email.EmailAuthTestSupport.Reply;
import com.fitcore.api.infrastructure.mail.FakeSes;
import com.fitcore.api.infrastructure.mail.FitcoreMail;
import com.fitcore.api.infrastructure.mail.TransactionalMail;
import com.fitcore.api.infrastructure.mail.TransactionalMail.Message;

/** 켜진 서버. 가입, 재설정, 연결 규칙 자체는 EmailAuthFlowTest 가 확인한다. */
@ExtendWith(OutputCaptureExtension.class)
class SesMailFlowTest extends SesMailTestSupport {
    private static final FakeSes SES = new FakeSes();

    @TestBean(name = "fitcoreMail")
    private FitcoreMail mail;
    @Autowired
    private ApplicationContext context;
    @Autowired
    private LoggingSystem logging;

    static FitcoreMail mail() {
        return SES.mail("true");
    }

    @BeforeEach
    void emptyMailbox() {
        SES.reset();
    }

    @Test
    void theSignupAndRecoveryCodesArriveThroughSesAndWork() throws Exception {
        String email = newEmail();

        Reply signup = call(SIGNUP, Map.of("email", email.toUpperCase()));
        assertThat(signup.outcome()).isEqualTo("202");
        Message verification = SES.next();
        assertThat(verification.to()).isEqualTo(email);
        assertThat(verification.subject()).contains("회원가입");
        assertThat(call(SIGNUP, Map.of("email", email)).outcome()).isEqualTo("429 RATE_LIMITED");
        assertThat(completeSignup(signup, verification).outcome()).isEqualTo("201");

        Reply forgot = call(FORGOT, Map.of("email", email));
        assertThat(forgot.outcome()).isEqualTo("202");
        Message recovery = SES.next();
        assertThat(recovery.to()).isEqualTo(email);
        assertThat(recovery.subject()).contains("비밀번호 재설정");
        assertThat(call(FORGOT, Map.of("email", email)).outcome()).isEqualTo("429 RATE_LIMITED");
        assertThat(setPassword("/password/reset", forgot, recovery, NEW_PASSWORD, null).outcome()).isEqualTo("204");
        Message changed = SES.next();
        assertThat(changed.to()).isEqualTo(email);
        assertThat(changed.subject()).contains("비밀번호가 바뀌었습니다");

        assertThat(login(email, PASSWORD).outcome()).isEqualTo("401 EMAIL_LOGIN_FAILED");
        assertThat(login(email, NEW_PASSWORD).outcome()).isEqualTo("200");
        assertThat(SES.attempts()).isEqualTo(3); // 한도에 걸린 요청은 SES 까지 가지 않는다.
    }

    @Test
    void theLinkingCodeArrivesThroughSesAndWorks() throws Exception {
        String token = socialLogin();
        String email = newEmail();

        Reply link = call(LINK, Map.of("email", email), token);
        assertThat(link.outcome()).isEqualTo("202");
        Message verification = SES.next();
        assertThat(verification.to()).isEqualTo(email);
        assertThat(verification.subject()).contains("이메일 로그인 연결");
        assertThat(setPassword("/link/confirm", link, verification, PASSWORD, token).outcome()).isEqualTo("204");

        assertThat(login(email, PASSWORD).outcome()).isEqualTo("200");
        assertThat(SES.attempts()).isEqualTo(1);
    }

    @Test
    void sesIsTheOnlyWayOutAndTheStatusSaysItIsOn() throws Exception {
        assertThat(context.getBeansOfType(TransactionalMail.class)).containsOnlyKeys("sesTransactionalMail");
        assertThat(status(socialLogin()).body().toString()).isEqualTo("{\"available\":true}");
    }

    /** SES 가 거절해도 답은 같다. 거절한 응답에는 주소와 코드가 들어 있다. */
    @Test
    void neitherAcceptedNorRefusedMailsAreLoggedEvenAtDebugLevel(CapturedOutput output) throws Exception {
        List<String> loggers = List.of("org.springframework.web", "org.springframework.mail", "com.fitcore");
        String email = newEmail();
        List<String> secrets = new ArrayList<>(List.of(email, FakeSes.USERNAME, FakeSes.PASSWORD));
        loggers.forEach(name -> logging.setLogLevel(name, LogLevel.DEBUG));
        try {
            Reply signup = call(SIGNUP, Map.of("email", email));
            Message accepted = SES.next();
            assertThat(completeSignup(signup, accepted).outcome()).isEqualTo("201");

            SES.refusing = true;
            assertThat(call(FORGOT, Map.of("email", email)).outcome()).isEqualTo("202");
            Message refused = SES.next();
            await().atMost(Duration.ofSeconds(10))
                .until(() -> output.getAll().contains("event=email_failed reason=not_accepted"));
            for (Message message : List.of(accepted, refused)) {
                String code = codeIn(message);
                secrets.addAll(List.of(code, code.substring(0, 4) + "-" + code.substring(4), message.subject()));
            }
        } finally {
            loggers.forEach(name -> logging.setLogLevel(name, null));
        }
        assertThat(output.getAll()).contains("to [EmailRequest[redacted]]"); // DEBUG 로그가 실제로 켜졌다.
        assertThat(secrets).hasSize(9).noneMatch(output.getAll()::contains);
        assertThat(SES.attempts()).isEqualTo(2); // 다시 보내지 않는다.
    }

    private Reply completeSignup(Reply started, Message mail) throws Exception {
        return call("/signup/complete", Map.of("challengeId", started.text("challengeId"), "code", codeIn(mail),
            "password", PASSWORD, "invitationCode", "synthetic"));
    }

    private Reply setPassword(String path, Reply started, Message mail, String password, String token)
        throws Exception {
        return call(path, Map.of("challengeId", started.text("challengeId"), "code", codeIn(mail),
            "password", password), token);
    }

    private Reply login(String email, String password) throws Exception {
        return call("/login", Map.of("email", email, "password", password));
    }
}
