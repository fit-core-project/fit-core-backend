package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MasterIdentityTest {

    @Test
    void matchesOnlyTheExactProviderAndSubject() {
        MasterIdentity identity = new MasterIdentity(true, "naver", "Subject-A");

        assertThat(identity.matches("naver", "Subject-A")).isTrue();
        assertThat(identity.matches("naver", "subject-a")).isFalse();
        assertThat(identity.matches("naver", "Subject-A ")).isFalse();
        assertThat(identity.matches("google", "Subject-A")).isFalse();
        assertThat(identity.matches("naver", null)).isFalse();
    }

    @Test
    void staysOffWhenDisabledOrIncomplete() {
        assertOff(new MasterIdentity(false, "google", "subject"), "google", "subject");
        assertOff(new MasterIdentity(true, "", ""), "", "");
        assertOff(new MasterIdentity(true, "google", " "), "google", " ");
        assertOff(new MasterIdentity(true, "google", " subject"), "google", " subject");
        assertOff(new MasterIdentity(true, "GOOGLE", "subject"), "GOOGLE", "subject");
        assertOff(new MasterIdentity(true, "demo", "subject"), "demo", "subject");
        // 카카오 응답에 id 가 없으면 고유 ID가 문자열 "null" 이 된다.
        assertOff(new MasterIdentity(true, "kakao", "null"), "kakao", "null");
    }

    @Test
    void masksEmailWithoutShowingTheWholeLocalPart() {
        assertThat(AccountAccessStore.maskEmail("trainer@fitcore.test")).isEqualTo("tr***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail("ab@fitcore.test")).isEqualTo("a***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail("a@fitcore.test")).isEqualTo("***@fitcore.test");
        assertThat(AccountAccessStore.maskEmail(null)).isEqualTo("***");
    }

    private static void assertOff(MasterIdentity identity, String provider, String subject) {
        assertThat(identity.configured()).isFalse();
        assertThat(identity.matches(provider, subject)).isFalse();
    }
}
