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
    void matchesOnlyTheExactProviderAndSubject() {
        MasterIdentity identity = legacy(true, "naver", "Subject-A");

        assertThat(identity.matches("naver", "Subject-A")).isTrue();
        assertThat(identity.matches("naver", "subject-a")).isFalse();
        assertThat(identity.matches("naver", "Subject-A ")).isFalse();
        assertThat(identity.matches("google", "Subject-A")).isFalse();
        assertThat(identity.matches("naver", null)).isFalse();
    }

    @Test
    void legacySettingIsNotBoundToAUser() {
        MasterIdentity identity = legacy(true, "naver", "Subject-A");

        assertThat(identity.userBound()).isFalse();
        assertThat(identity.matches("naver", "Subject-A", "any-user")).isTrue();
        assertThat(identity.lists("any-user")).isFalse();
    }

    @Test
    void staysOffWhenDisabledOrIncomplete() {
        assertOff(legacy(false, "google", "subject"), "google", "subject");
        assertOff(legacy(true, "", ""), "", "");
        assertOff(legacy(true, "google", " "), "google", " ");
        assertOff(legacy(true, "google", " subject"), "google", " subject");
        assertOff(legacy(true, "GOOGLE", "subject"), "GOOGLE", "subject");
        assertOff(legacy(true, "demo", "subject"), "demo", "subject");
        // 카카오 응답에 id 가 없으면 고유 ID가 문자열 "null" 이 된다.
        assertOff(legacy(true, "kakao", "null"), "kakao", "null");
    }

    @Test
    void identitiesMatchOnlyTheirOwnUserWithExactCase() {
        MasterIdentity identity = identities("google:Sub-A:User-1,kakao:123:User-1,naver:Sub-A:User-2");

        assertThat(identity.userBound()).isTrue();
        assertThat(identity.owners()).hasSize(3);
        assertThat(identity.matches("google", "Sub-A", "User-1")).isTrue();
        assertThat(identity.matches("kakao", "123", "User-1")).isTrue();
        assertThat(identity.matches("naver", "Sub-A", "User-2")).isTrue();

        assertThat(identity.matches("google", "Sub-A", "User-2")).isFalse();
        assertThat(identity.matches("google", "Sub-A", "user-1")).isFalse();
        assertThat(identity.matches("google", "sub-a", "User-1")).isFalse();
        assertThat(identity.matches("kakao", "Sub-A", "User-1")).isFalse();
        assertThat(identity.matches("google", "Sub-A", null)).isFalse();
        assertThat(identity.lists("User-2")).isTrue();
        assertThat(identity.lists("user-2")).isFalse();
        assertThat(identity.lists(null)).isFalse();
    }

    /** 올바른 항목이 섞여 있어도 하나라도 잘못되면 전부 끈다. */
    @ParameterizedTest
    @ValueSource(strings = {
        " ", ",", "::", "google", "google:s", "google:s:", "google::u", ":s:u", "google:s:u:x",
        "google:s:u,", ",google:s:u", "google:s:u,,kakao:k:u", "google:s:u,kakao:k",
        " google:s:u", "google:s:u ", "google:s:u, kakao:k:u", "google: s:u", "google:s :u", "google:s: u",
        "google:s:u\n", "google:s\t1:u", "google:s\u00a0:u", "google:s\u200b:u",
        "GOOGLE:s:u", "Google:s:u", "demo:s:u", "google:s:u,github:g:u",
        "google:null:u", "google:s:null",
        "google:s:u,google:s:u", "google:s:u,google:s:other",
        "google:a:u,google:b:u,google:c:u,google:d:u"
    })
    void malformedIdentitiesTurnEverythingOff(String value) {
        MasterIdentity identity = identities(value);

        assertThat(identity.configured()).isFalse();
        assertThat(identity.matches("google", "s")).isFalse();
        assertThat(identity.matches("google", "s", "u")).isFalse();
        assertThat(identity.lists("u")).isFalse();
    }

    @Test
    void mixingWithAnyLegacyValueTurnsBothOff() {
        String valid = "google:s:u";
        assertOff(new MasterIdentity(true, "google", "s", valid), "google", "s");
        assertOff(new MasterIdentity(true, "naver", "legacy", valid), "naver", "legacy");
        assertOff(new MasterIdentity(true, "google", "", valid), "google", "s");
        assertOff(new MasterIdentity(true, "", "s", valid), "google", "s");
        assertOff(new MasterIdentity(true, " ", "", valid), "google", "s");
        // 잘못된 identities 는 기존 설정으로 되돌아가지 않는다.
        assertOff(new MasterIdentity(true, "google", "s", "broken"), "google", "s");
    }

    @Test
    void identitiesStillNeedTheEnabledSwitch() {
        assertOff(new MasterIdentity(false, "", "", "google:s:u"), "google", "s");
    }

    @Test
    void readsIdentitiesFromTheEnvironmentVariable() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "test-systemEnvironment", Map.of(
                    "APP_TRAINER_MASTER_ENABLED", "true",
                    "APP_TRAINER_MASTER_IDENTITIES", "google:Sub-A:User-1,naver:Sub-B:User-2")));
            context.register(MasterIdentity.class);
            context.refresh();

            MasterIdentity identity = context.getBean(MasterIdentity.class);
            assertThat(identity.matches("google", "Sub-A", "User-1")).isTrue();
            assertThat(identity.matches("naver", "Sub-B", "User-2")).isTrue();
        }
    }

    @Test
    void masksEmailWithoutShowingTheWholeLocalPart() {
        assertThat(AccountAccessStore.maskEmail("trainer@fitcore.test")).isEqualTo("tr***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail("ab@fitcore.test")).isEqualTo("a***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail("a@fitcore.test")).isEqualTo("***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail(null)).isEqualTo("***");
    }

    private static MasterIdentity legacy(boolean enabled, String provider, String subject) {
        return new MasterIdentity(enabled, provider, subject, "");
    }

    private static MasterIdentity identities(String value) {
        return new MasterIdentity(true, "", "", value);
    }

    private static void assertOff(MasterIdentity identity, String provider, String subject) {
        assertThat(identity.configured()).isFalse();
        assertThat(identity.matches(provider, subject)).isFalse();
    }
}
