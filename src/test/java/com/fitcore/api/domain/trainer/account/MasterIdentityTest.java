package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class MasterIdentityTest {

    @Test
    void matchesOnlyTheExactKakaoSubject() {
        MasterIdentity identity = new MasterIdentity(true, "kakao", "Subject-A");

        assertThat(identity.configured()).isTrue();
        assertThat(identity.subject()).contains("Subject-A");
        assertThat(identity.matches("kakao", "Subject-A")).isTrue();
        assertThat(identity.matches("kakao", "subject-a")).isFalse();
        assertThat(identity.matches("kakao", "Subject-A ")).isFalse();
        assertThat(identity.matches("kakao", null)).isFalse();
        assertThat(identity.matches("KAKAO", "Subject-A")).isFalse();
        assertThat(identity.matches("google", "Subject-A")).isFalse();
        assertThat(identity.matches("naver", "Subject-A")).isFalse();
        assertThat(identity.matches(null, "Subject-A")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"google", "naver", "demo", "", " ", "KAKAO", "Kakao", " kakao", "kakao ", "kakao,google"})
    void anyOtherProviderTurnsItOff(String provider) {
        assertOff(new MasterIdentity(true, provider, "subject"), provider, "subject");
        assertOff(new MasterIdentity(true, provider, "subject"), "kakao", "subject");
    }

    /** 카카오 응답에 id 가 없으면 고유 ID가 문자열 "null" 이 된다. */
    @ParameterizedTest
    @ValueSource(strings = {"", " ", " subject", "subject ", "sub ject", "subject\n", "subject\u00a0", "subject\u200b", "null"})
    void unusableSubjectTurnsItOff(String subject) {
        assertOff(new MasterIdentity(true, "kakao", subject), "kakao", subject);
    }

    @Test
    void staysOffUnlessEnabled() {
        assertOff(new MasterIdentity(false, "kakao", "subject"), "kakao", "subject");
    }

    @Test
    void readsOnlyTheThreeEnvironmentVariables() {
        MasterIdentity identity = fromEnvironment(Map.of(
            "APP_TRAINER_MASTER_ENABLED", "true",
            "APP_TRAINER_MASTER_PROVIDER", "kakao",
            "APP_TRAINER_MASTER_SUBJECT", "Subject-A",
            "APP_TRAINER_MASTER_IDENTITIES", "google:Sub-B:User-1"));
        assertThat(identity.matches("kakao", "Subject-A")).isTrue();
        assertThat(identity.matches("google", "Sub-B")).isFalse();

        // 여러 명을 적던 예전 설정만 남아 있으면 관리자는 없다.
        assertThat(fromEnvironment(Map.of(
            "APP_TRAINER_MASTER_ENABLED", "true",
            "APP_TRAINER_MASTER_IDENTITIES", "kakao:Subject-A:User-1,google:Sub-B:User-2")).configured()).isFalse();
        assertThat(fromEnvironment(Map.of()).configured()).isFalse();
    }

    @Test
    void masksEmailWithoutShowingTheWholeLocalPart() {
        assertThat(AccountAccessStore.maskEmail("trainer@fitcore.test")).isEqualTo("tr***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail("ab@fitcore.test")).isEqualTo("a***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail("a@fitcore.test")).isEqualTo("***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail(null)).isEqualTo("***");
    }

    private static MasterIdentity fromEnvironment(Map<String, Object> variables) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources()
                .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", variables));
            context.register(MasterIdentity.class);
            context.refresh();
            return context.getBean(MasterIdentity.class);
        }
    }

    private static void assertOff(MasterIdentity identity, String provider, String subject) {
        assertThat(identity.configured()).isFalse();
        assertThat(identity.subject()).isEmpty();
        assertThat(identity.matches(provider, subject)).isFalse();
    }
}
