package com.fitcore.api.global.auth.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.cloud.CloudPlatform;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ForwardedHeaderFilter;

/** 주소는 모두 문서용 대역(192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24, 2001:db8::/32)이다. */
class ClientAddressTest {
    private static final String REAL = "203.0.113.7";

    // ---------------------------------------------------------------- 프록시(루프백)에서 온 연결

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.9.9.9", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1"})
    void onlyTheLastValueCountsWhenTheProxyOnThisServerConnects(String loopback) {
        assertThat(client(loopback, REAL)).isEqualTo(REAL);
        for (String forged : new String[] {"198.51.100.1", "198.51.100.2, 192.0.2.1", "127.0.0.1", "unknown", ","}) {
            assertThat(client(loopback, forged + ", " + REAL)).as(forged).isEqualTo(REAL);
        }
    }

    @Test
    void theLastLineCountsWhenTheHeaderIsRepeated() {
        assertThat(client("127.0.0.1", "198.51.100.1", "198.51.100.2, 192.0.2.1", "192.0.2.2,\t" + REAL + " "))
            .isEqualTo(REAL);
    }

    /** 앞의 값은 보낸 사람이 적은 것일 수 있다. 마지막 값을 못 쓴다고 앞의 값을 쓰지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "unknown", "localhost", "example.com", "dead.beef", "a", "203.0.113.7:443",
        "[2001:db8::1]", "[2001:db8::1]:443", "2001:db8::1%eth0", "fe80::1%1", "203.0.113", "203.0.113.256",
        "203.0.113.07", "0xcb.0.113.7", "3405803783", "203.0.113.7.1", "1:2", ":::", "2001:db8::1::2", "12345::1",
        ".:1", "g::1", "203.0.113.7;", "for=203.0.113.7", "２０３.0.113.7", "203.0.113.7\u0000"})
    void aLastValueThatIsNotAnAddressFallsBackToTheConnectionNotToAnEarlierValue(String last) {
        assertThat(client("127.0.0.1", "198.51.100.1, " + last)).isEqualTo("127.0.0.1");
        assertThat(client("127.0.0.1", "198.51.100.1", last)).isEqualTo("127.0.0.1");
    }

    @Test
    void withoutTheHeaderTheConnectionCounts() {
        assertThat(client("127.0.0.1")).isEqualTo("127.0.0.1");
    }

    /** 표기를 바꿔 가며 한도를 여러 개 쓸 수 없다. */
    @ParameterizedTest
    @CsvSource({
        "2001:db8::1, 2001:0DB8:0:0:0:0:0:0001",
        "2001:db8::1, 2001:db8:0::0.0.0.1",
        "203.0.113.7, ::ffff:203.0.113.7",
        "203.0.113.7, ::FFFF:cb00:7107"})
    void oneAddressIsOneClientHoweverItIsWritten(String address, String same) {
        assertThat(client("127.0.0.1", same)).isEqualTo(client("127.0.0.1", address)).isNotEqualTo("127.0.0.1");
        assertThat(client(same)).isEqualTo(client(address));
    }

    /** 게이트를 지난 잘못된 값은 JDK 가 이름을 찾기 전에 IPv6 형식 오류로 끝낸다. */
    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.7:443", "1:2", ":::", "2001:db8::1::2", "12345::1"})
    void nothingIsLookedUpInDns(String malformed) {
        assertThatThrownBy(() -> InetAddress.getByName(malformed)).isInstanceOf(UnknownHostException.class)
            .hasMessageContaining("invalid IPv6 address");
    }

    // ---------------------------------------------------------------- 프록시를 거치지 않은 연결

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.50", "10.0.0.5", "172.17.0.1", "192.168.0.2", "2001:db8:0:0:0:0:0:50"})
    void aDirectConnectionCannotNameItsOwnAddress(String peer) {
        MockHttpServletRequest request = request(peer, REAL, "127.0.0.1");
        request.addHeader("Forwarded", "for=" + REAL);
        request.addHeader("X-Real-IP", REAL);
        assertThat(EmailAuthController.client(request)).isEqualTo(peer);
    }

    @Test
    void aPeerThatIsNotAPlainAddressIsNeverTreatedAsTheProxy() {
        assertThat(client("fe80:0:0:0:0:0:0:1%eth0", REAL)).isEqualTo("fe80:0:0:0:0:0:0:1%eth0");
        assertThat(client("localhost", REAL)).isEqualTo("localhost");
        assertThat(client(null, REAL)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "192.0.2.50"})
    void otherAddressHeadersAreIgnored(String peer) {
        MockHttpServletRequest request = request(peer);
        for (String header : new String[] {"Proxy-Client-IP", "WL-Proxy-Client-IP", "X-Real-IP", "X-Client-IP",
            "CF-Connecting-IP", "True-Client-IP", "HTTP_CLIENT_IP"}) {
            request.addHeader(header, REAL);
        }
        request.addHeader("Forwarded", "for=" + REAL);
        assertThat(EmailAuthController.client(request)).isEqualTo(peer);
    }

    // ---------------------------------------------------------------- 서버 설정

    /** server.forward-headers-strategy=framework 이면 이 필터가 요청을 감싸고 Forwarded 헤더로 주소를 바꾼다. */
    @Test
    void theForwardedHeaderFilterCannotReplaceTheConnection() throws Exception {
        MockHttpServletRequest direct = request("192.0.2.50", "198.51.100.1");
        direct.addHeader("Forwarded", "for=198.51.100.2");
        MockHttpServletRequest proxied = request("127.0.0.1", "198.51.100.1, " + REAL);
        proxied.addHeader("Forwarded", "for=198.51.100.2");

        assertThat(throughForwardedHeaderFilter(direct)).isEqualTo("198.51.100.2 -> 192.0.2.50");
        assertThat(throughForwardedHeaderFilter(proxied)).isEqualTo("198.51.100.2 -> " + REAL);
    }

    /** 이 설정들이 없어야 서버가 알려 주는 주소가 실제로 연결한 주소다. 배포 환경변수는 여기서 볼 수 없다. */
    @ParameterizedTest
    @ValueSource(strings = {"prod", "local", "dev"})
    void noPackagedSettingLetsAHeaderReplaceTheConnection(String profile) {
        new ApplicationContextRunner().withPropertyValues("spring.profiles.active=" + profile)
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .run(context -> {
                assertThat(context.getEnvironment().getProperty("app.env")).isNotNull(); // 설정 파일을 읽었다.
                Binder binder = Binder.get(context.getEnvironment());
                assertThat(binder.bind("server.forward-headers-strategy", String.class).isBound()).isFalse();
                assertThat(binder.bind("server.tomcat.remoteip.remote-ip-header", String.class).isBound()).isFalse();
                assertThat(binder.bind("server.tomcat.remoteip.protocol-header", String.class).isBound()).isFalse();
                // 클라우드로 인식하면 Spring Boot 가 전달 헤더를 스스로 켠다.
                assertThat(CloudPlatform.getActive(context.getEnvironment())).isNull();
            });
    }

    // ---------------------------------------------------------------- helpers

    /** "감싼 요청이 말하는 주소 -> 한도를 세는 주소" */
    private static String throughForwardedHeaderFilter(MockHttpServletRequest request) throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        new ForwardedHeaderFilter().doFilter(request, new MockHttpServletResponse(), (wrapped, response) -> {
            HttpServletRequest received = (HttpServletRequest) wrapped;
            seen.set(received.getRemoteAddr() + " -> " + EmailAuthController.client(received));
        });
        return seen.get();
    }

    private static String client(String peer, String... forwardedFor) {
        return EmailAuthController.client(request(peer, forwardedFor));
    }

    private static MockHttpServletRequest request(String peer, String... forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(peer);
        for (String line : forwardedFor) {
            request.addHeader("X-Forwarded-For", line);
        }
        return request;
    }
}
