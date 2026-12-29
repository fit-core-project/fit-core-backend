package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DelegationTotpTest {
    /** RFC 6238 부록 B 의 SHA-1 비밀 값. */
    private static final byte[] SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    /** RFC 6238 부록 B. 8자리 예시의 뒤 6자리가 6자리 코드다. */
    @ParameterizedTest
    @CsvSource({"59, 287082", "1111111109, 081804", "1111111111, 050471", "1234567890, 005924",
        "2000000000, 279037", "20000000000, 353130"})
    void matchesThePublishedVectors(long seconds, String code) {
        assertThat(DelegationTotp.code(SECRET, seconds / DelegationTotp.STEP_SECONDS)).isEqualTo(code);
        assertThat(DelegationTotp.verify(SECRET, code, Instant.ofEpochSecond(seconds), 0))
            .hasValue(seconds / DelegationTotp.STEP_SECONDS);
    }

    @Test
    void acceptsOneStepEitherWayAndNothingAlreadyUsed() {
        Instant now = Instant.ofEpochSecond(1_234_567_890L);
        long current = now.getEpochSecond() / DelegationTotp.STEP_SECONDS;
        for (long step = current - 3; step <= current + 3; step++) {
            String code = DelegationTotp.code(SECRET, step);
            assertThat(DelegationTotp.verify(SECRET, code, now, 0).isPresent()).isEqualTo(Math.abs(step - current) <= 1);
            assertThat(DelegationTotp.verify(SECRET, code, now, step)).isEmpty();
        }
        // 다음 단계를 쓴 뒤에는 그 앞의 코드도 끝난다.
        assertThat(DelegationTotp.verify(SECRET, DelegationTotp.code(SECRET, current), now, current + 1)).isEmpty();
    }

    /** RFC 4648 의 예시와 인증 앱 문서에서 쓰는 값. */
    @Test
    void writesTheSecretTheWayAuthenticatorAppsReadIt() {
        assertThat(DelegationTotp.base32("fooba".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTB");
        assertThat(DelegationTotp.base32(SECRET)).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
        assertThat(DelegationTotp.base32(new byte[] {-1, -1, -1, -1, -1})).isEqualTo("77777777");
        assertThatThrownBy(() -> DelegationTotp.base32(new byte[4])).isInstanceOf(IllegalArgumentException.class);
    }
}
