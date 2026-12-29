package com.fitcore.api.domain.trainer.cost;

import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.CLAIM_BODY;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.CLAIM_REQUEST_MAC;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.CLAIM_RESPONSE_MAC;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.KEY;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.NONCE;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.NOW;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.RESERVATION;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.ascii;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.hmac;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** 서명, 본문 표기, 기동 조건. DB 와 네트워크를 쓰지 않는다. */
class PrivateDispatchContractTest {
    private static final Map<String, String> SETTINGS = Map.of(
        "fit.trainer.cost.enabled", "true",
        "FITCORE_AI_CLAIM_BIND", "100.127.255.254",
        "FITCORE_AI_CLAIM_PEER", "100.127.255.253",
        "FITCORE_AI_INTERNAL_TOKEN", KEY);
    private static final Map<String, String> ISOLATED = Map.of(
        "FITCORE_AI_CLAIM_BIND", "10.203.77.1",
        "FITCORE_AI_CLAIM_PEER", "10.203.77.2");

    // ---------------------------------------------------------------- 서명

    /** Python 쪽도 같은 값을 써야 한다. 고정값은 직접 계산한 HMAC 과 운영 코드 양쪽에 맞는다. */
    @Test
    void sharedFixtureHasTheSameSignaturesOnBothSides() {
        byte[] body = ascii(CLAIM_BODY);
        PrivateDispatchMac mac = new PrivateDispatchMac(KEY);

        assertThat(List.of(hmac("fitcore-dispatch-v1:", body), hmac("fitcore-approved-v1:", body)))
            .containsExactly(CLAIM_REQUEST_MAC, CLAIM_RESPONSE_MAC);
        assertThat(mac.signed(body, CLAIM_REQUEST_MAC)).isTrue();
        assertThat(mac.approval(body)).isEqualTo(CLAIM_RESPONSE_MAC);
    }

    @Test
    void signatureCoversEveryByteAndOnlyTheRequestDirection() {
        byte[] body = ascii(CLAIM_BODY);
        PrivateDispatchMac mac = new PrivateDispatchMac(KEY);

        for (int i = 0; i < body.length; i++) {
            byte[] changed = body.clone();
            changed[i] ^= 1;
            assertThat(mac.signed(changed, CLAIM_REQUEST_MAC)).isFalse();
        }
        assertThat(mac.signed(body, CLAIM_RESPONSE_MAC)).isFalse();
        assertThat(mac.signed(body, CLAIM_REQUEST_MAC.toUpperCase())).isFalse();
        assertThat(mac.signed(body, CLAIM_REQUEST_MAC.substring(1))).isFalse();
        assertThat(mac.signed(body, CLAIM_REQUEST_MAC + "\n")).isFalse();
        assertThat(mac.signed(body, "")).isFalse();
        assertThat(mac.signed(body, null)).isFalse();
        assertThat(new PrivateDispatchMac("y".repeat(32)).signed(body, CLAIM_REQUEST_MAC)).isFalse();
    }

    @Test
    void keyMustBePrintableAsciiOfTheAgreedLengthAndIsNeverEchoed() {
        new PrivateDispatchMac("~".repeat(256));
        for (String key : new String[] {null, "", "x".repeat(31), "x".repeat(257), "x".repeat(31) + " ",
            "x".repeat(32) + "\n", "x".repeat(32) + "é"}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new PrivateDispatchMac(key))
                .withMessage("private dispatch key");
        }
        assertThat(config(Map.of()).orElseThrow().toString()).doesNotContain(KEY);
    }

    // ---------------------------------------------------------------- 본문

    @Test
    void bothMessagesAreReadExactly() {
        assertThat(PrivateDispatchRequest.parse(ascii(CLAIM_BODY))).contains(new PrivateDispatchRequest(
            true, 1_800_000_000L, NONCE, RESERVATION, "DIET", "gpt-5.4", 98_304, 4_096));
        assertThat(PrivateDispatchRequest.parse(ascii("UNUSED|1800000000|" + NONCE + "|" + RESERVATION)))
            .contains(new PrivateDispatchRequest(false, 1_800_000_000L, NONCE, RESERVATION, null, null, 0, 0));
        for (String feature : List.of("WORKOUT", "ROUTINE", "SUPPLEMENT")) {
            assertThat(PrivateDispatchRequest.parse(ascii(CLAIM_BODY.replace("DIET", feature)))).isPresent();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "CLAIM;claim", "CLAIM;UNUSED", "CLAIM;RELEASE", "1800000000;01800000000", "1800000000;+1800000000",
        "1800000000;-1800000000", "1800000000;1800000000.0", "1800000000;''", "1800000000;99999999999999999999",
        "0123456789abcdef0123456789abcdef;0123456789ABCDEF0123456789ABCDEF",
        "0123456789abcdef0123456789abcdef;0123456789abcdef0123456789abcde",
        "0123456789abcdef0123456789abcdef;0123456789abcdef0123456789abcdef0",
        "11111111-1111-4111-8111-111111111111;AAAAAAAA-1111-4111-8111-111111111111",
        "11111111-1111-4111-8111-111111111111;11111111111141118111111111111111",
        "DIET;diet", "DIET;IMAGE", "DIET;''", "gpt-5.4;''", "gpt-5.4;gpt 5.4", "gpt-5.4;gpt|5.4",
        "98304;0", "98304;-1", "98304;098304", "98304;9999999999", "4096;0", "4096;4096.0", "4096;''", "4096;4096|1"
    })
    void anyOtherSpellingIsRefused(String part, String replacement) {
        assertThat(PrivateDispatchRequest.parse(ascii(CLAIM_BODY.replace(part, replacement)))).isEmpty();
    }

    @Test
    void surroundingOrNonAsciiBytesAreRefused() {
        for (String body : List.of("", " " + CLAIM_BODY, CLAIM_BODY + " ", CLAIM_BODY + "\n", CLAIM_BODY + "\r\n",
            CLAIM_BODY + "\0", CLAIM_BODY + "\n" + CLAIM_BODY, CLAIM_BODY + "|", CLAIM_BODY.replace("gpt", "gpté"),
            // 전각 숫자
            CLAIM_BODY.replace("4096", "４０９６"),
            "UNUSED|1800000000|" + NONCE + "|" + RESERVATION + "|DIET")) {
            assertThat(PrivateDispatchRequest.parse(body.getBytes(StandardCharsets.UTF_8))).isEmpty();
        }
    }

    @Test
    void timeMayDifferByThirtySecondsEitherWay() {
        PrivateDispatchRequest request = PrivateDispatchRequest.parse(ascii(CLAIM_BODY)).orElseThrow();

        assertThat(request.freshAt(NOW.plusSeconds(30))).isTrue();
        assertThat(request.freshAt(NOW.minusSeconds(30))).isTrue();
        assertThat(request.freshAt(NOW.plusSeconds(31))).isFalse();
        assertThat(request.freshAt(NOW.minusSeconds(31))).isFalse();
    }

    // ---------------------------------------------------------------- 기동 조건

    @Test
    void listenerUsesOnlyTheConfiguredAddressAndTheFixedPort() throws Exception {
        PrivateDispatchConfig config = config(Map.of()).orElseThrow();

        assertThat(config.bind()).isEqualTo(new InetSocketAddress(address(127, 255, 254), 18081));
        assertThat(config.peer()).isEqualTo(address(127, 255, 253));
        assertThat(config(Map.of("FITCORE_AI_CLAIM_BIND", "100.64.0.0")).orElseThrow().bind().getAddress())
            .isEqualTo(address(64, 0, 0));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "false", "TRUE", "1", "yes"})
    void costProtectionMustBeOnExactly(String enabled) {
        assertThat(config(override("fit.trainer.cost.enabled", enabled))).isEmpty();
    }

    @Test
    void nothingIsOpenedWhenNeitherAddressIsSet() {
        Map<String, String> values = new HashMap<>(SETTINGS);
        values.remove("FITCORE_AI_CLAIM_BIND");
        values.put("FITCORE_AI_CLAIM_PEER", " ");
        assertThat(PrivateDispatchConfig.read(values::get)).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "0.0.0.0", "127.0.0.1", "::", "::1", "192.168.0.10", "8.8.8.8", "100.63.255.255",
        "100.128.0.0", "100.64.0.256", "100.64.0", "100.064.0.1", "100.64.0.01", "100.64.0.1 ", "100.64.0.1:18081",
        "100.64.0.1/10", "1681915905", "localhost", "pc.example.ts.net", "::ffff:100.64.0.1", "fd7a:115c:a1e0::1",
        // 격리 네임스페이스 주소는 짝으로만 받는다. 한쪽만 Tailscale 과 섞을 수 없다.
        "10.203.77.1", "10.203.77.2"})
    void eitherAddressMustBeALiteralTailscaleAddress(String address) {
        for (String name : List.of("FITCORE_AI_CLAIM_BIND", "FITCORE_AI_CLAIM_PEER")) {
            assertThatIllegalArgumentException().isThrownBy(() -> config(override(name, address)))
                .withMessage("private dispatch address");
        }
    }

    @Test
    void isolatedNamespacePairIsAcceptedOnTheFixedPort() throws Exception {
        PrivateDispatchConfig config = config(ISOLATED).orElseThrow();

        assertThat(config.bind()).isEqualTo(
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, (byte) 203, 77, 1}), 18081));
        assertThat(config.peer()).isEqualTo(InetAddress.getByAddress(new byte[] {10, (byte) 203, 77, 2}));
    }

    @ParameterizedTest
    @CsvSource({
        // 뒤바꾸거나 같은 주소
        "10.203.77.2, 10.203.77.1", "10.203.77.1, 10.203.77.1", "10.203.77.2, 10.203.77.2",
        // 이웃 주소
        "10.203.77.1, 10.203.77.0", "10.203.77.1, 10.203.77.3", "10.203.77.0, 10.203.77.2", "10.203.77.3, 10.203.77.2",
        "10.203.77.1, 10.203.78.2", "10.203.76.1, 10.203.77.2", "10.0.0.1, 10.0.0.2",
        // 전체, 루프백, 공인 주소
        "0.0.0.0, 10.203.77.2", "10.203.77.1, 0.0.0.0", "::, 10.203.77.2", "127.0.0.1, 10.203.77.2",
        "10.203.77.1, 127.0.0.1", "8.8.8.8, 10.203.77.2", "10.203.77.1, 8.8.8.8",
        // 다른 표기와 빠진 값
        "10.203.77.01, 10.203.77.2", "'10.203.77.1 ', 10.203.77.2", "10.203.77.1, ' 10.203.77.2'",
        "10.203.77.1/30, 10.203.77.2", "10.203.77.1, 10.203.77.0/30", "10.203.77.1:18081, 10.203.77.2",
        "::ffff:10.203.77.1, 10.203.77.2", "10.203.77.1, ::ffff:10.203.77.2", "localhost, 10.203.77.2",
        "'', 10.203.77.2", "10.203.77.1, ''", ", 10.203.77.2", "10.203.77.1,"
    })
    void anyOtherIsolatedPairIsRefused(String bind, String peer) {
        Map<String, String> values = override("FITCORE_AI_CLAIM_BIND", bind);
        values.put("FITCORE_AI_CLAIM_PEER", peer);

        assertThatIllegalArgumentException().isThrownBy(() -> config(values)).withMessage("private dispatch address");
    }

    @Test
    void isolatedNamespacePairStillNeedsCostProtectionAndTheKey() {
        Map<String, String> values = new HashMap<>(ISOLATED);
        values.put("fit.trainer.cost.enabled", "false");
        assertThat(config(values)).isEmpty();

        values.put("fit.trainer.cost.enabled", "true");
        values.put("FITCORE_AI_INTERNAL_TOKEN", null);
        assertThatIllegalArgumentException().isThrownBy(() -> config(values)).withMessage("private dispatch key");
    }

    @Test
    void addressesMustDifferAndTheKeyMustBeUsable() {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> config(override("FITCORE_AI_CLAIM_PEER", "100.127.255.254")));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> config(override("FITCORE_AI_INTERNAL_TOKEN", null)));
    }

    /** 이 컴퓨터에 없는 주소라 창구를 열지 못한다. 다른 주소로 바꿔 열지 않고 앱은 그대로 뜬다. */
    @Test
    void applicationStartsWithTheListenerClosedWhenItCannotBeOpened() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PrivateDispatchLifecycle.class)
            .withBean(AiBudgetStore.class, () -> mock(AiBudgetStore.class))
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(PrivateDispatchLifecycle.class).isAutoStartup()).isFalse();
            assertThat(context.getBean(PrivateDispatchLifecycle.class).isRunning()).isFalse();
        });
        String[] complete = SETTINGS.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
            .toArray(String[]::new);
        runner.withPropertyValues(complete).withPropertyValues("FITCORE_AI_CLAIM_PEER=0.0.0.0").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(PrivateDispatchLifecycle.class).isAutoStartup()).isFalse();
        });
        runner.withPropertyValues(complete).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(PrivateDispatchLifecycle.class).isAutoStartup()).isTrue();
            assertThat(context.getBean(PrivateDispatchLifecycle.class).isRunning()).isFalse();
        });
    }

    @Test
    void lifecycleOpensAndClosesThePortAndCanBeRepeated() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        int port;
        try (var probe = new java.net.ServerSocket(0, 1, loopback)) {
            port = probe.getLocalPort();
        }
        InetSocketAddress bind = new InetSocketAddress(loopback, port);
        PrivateDispatchLifecycle lifecycle = new PrivateDispatchLifecycle(
            Optional.of(new PrivateDispatchConfig(bind, loopback, new PrivateDispatchMac(KEY))), null,
            java.time.Clock.systemUTC());

        for (int i = 0; i < 2; i++) {
            lifecycle.start();
            lifecycle.start();
            assertThat(lifecycle.isRunning()).isTrue();
            new java.net.Socket(loopback, port).close();
            lifecycle.stop();
            lifecycle.stop();
            assertThat(lifecycle.isRunning()).isFalse();
            assertThatThrownBy(() -> new java.net.Socket(loopback, port).close())
                .isInstanceOf(java.net.ConnectException.class);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Optional<PrivateDispatchConfig> config(Map<String, String> overrides) {
        Map<String, String> values = new HashMap<>(SETTINGS);
        values.putAll(overrides);
        return PrivateDispatchConfig.read(values::get);
    }

    private static Map<String, String> override(String name, String value) {
        Map<String, String> values = new HashMap<>();
        values.put(name, value);
        return values;
    }

    private static InetAddress address(int second, int third, int fourth) throws Exception {
        return InetAddress.getByAddress(new byte[] {100, (byte) second, (byte) third, (byte) fourth});
    }
}
