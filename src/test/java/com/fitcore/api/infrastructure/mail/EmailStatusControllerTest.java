package com.fitcore.api.infrastructure.mail;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** application.properties 와 환경변수 이름까지 함께 확인한다. 메일은 보내지 않는다. */
class EmailStatusControllerTest {
    private static final String[] SETTINGS = {
        "APP_MAIL_FROM=sender@fitcore.test", "APP_MAIL_SMTP_USERNAME=synthetic-username",
        "APP_MAIL_SMTP_PASSWORD=synthetic-password"};

    private final ApplicationContextRunner context = new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(FitcoreMail.class, EmailStatusController.class);

    @Test
    void reportsOnlyThatMailIsAvailable() {
        assertStatus(context.withPropertyValues(SETTINGS).withPropertyValues("APP_MAIL_ENABLED=true"), true);
    }

    @Test
    void isOffUntilTheFlagIsSetEvenWithEverySetting() {
        assertStatus(context.withPropertyValues(SETTINGS), false);
    }

    @Test
    void aMalformedFlagOrMissingSettingDoesNotStopTheServerAndIsNotExplained() {
        assertStatus(context.withPropertyValues(SETTINGS).withPropertyValues("APP_MAIL_ENABLED=malformed"), false);
        assertStatus(context.withPropertyValues("APP_MAIL_ENABLED=true"), false);
    }

    private static void assertStatus(ApplicationContextRunner runner, boolean available) {
        runner.run(started -> {
            assertThat(started).hasNotFailed();
            assertThat(started.getBean("fitcoreMail")).isInstanceOf(FitcoreMail.class);
            MockMvcBuilders.standaloneSetup(started.getBean(EmailStatusController.class)).build()
                .perform(get("/api/v1/auth/email/status"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"available\":" + available + "}", JsonCompareMode.STRICT));
        });
    }
}
