package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.convention.TestBean;

import com.fitcore.api.infrastructure.mail.FakeSes;
import com.fitcore.api.infrastructure.mail.FitcoreMail;

/** 다른 설정은 모두 맞고 APP_MAIL_ENABLED 만 꺼진 서버. */
class SesMailDisabledTest extends SesMailTestSupport {
    private static final FakeSes SES = new FakeSes();

    @TestBean(name = "fitcoreMail")
    private FitcoreMail mail;

    static FitcoreMail mail() {
        return SES.mail("false");
    }

    @Test
    void everyMailRouteAnswersUnavailableAndTheStatusSaysSo() throws Exception {
        String token = socialLogin();
        int before = challenges();

        assertThat(status(token).body().toString()).isEqualTo("{\"available\":false}");
        for (String path : List.of(EmailAuthTestSupport.SIGNUP, EmailAuthTestSupport.FORGOT)) {
            assertThat(call(path, Map.of("email", EmailAuthTestSupport.newEmail())).outcome()).as(path)
                .isEqualTo("503 EMAIL_UNAVAILABLE");
        }
        assertThat(call(EmailAuthTestSupport.LINK, Map.of("email", EmailAuthTestSupport.newEmail()), token).outcome())
            .isEqualTo("503 EMAIL_UNAVAILABLE");

        assertThat(challenges()).isEqualTo(before);
        assertThat(SES.attempts()).isZero();
    }
}
