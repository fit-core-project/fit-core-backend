package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

import com.fitcore.api.domain.trainer.cost.PrepaidMode;
import com.fitcore.api.global.config.RestClientConfig;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/** 실제 aiRequestFactory 로 루프백 서버에만 묻는다. 외부 네트워크와 AI 서버는 쓰지 않는다. */
@ExtendWith(OutputCaptureExtension.class)
class PaidAiReadinessTest {
    private static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final String PATH = "/internal/ai/paid-readiness";
    private static final String ALL = "[\"ROUTINE\",\"DIET\",\"WORKOUT\",\"SUPPLEMENT\"]";
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private record Received(String line, Headers headers) {
    }

    private final HttpComponentsClientHttpRequestFactory factory = new RestClientConfig().aiRequestFactory(3, 65);
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile HttpHandler answer;
    private HttpServer server;

    @BeforeEach
    void open() throws IOException {
        server = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        server.createContext("/", exchange -> {
            received.add(new Received(exchange.getRequestMethod() + " " + exchange.getRequestURI(),
                exchange.getRequestHeaders()));
            answer.handle(exchange);
        });
        server.setExecutor(workers);
        server.start();
    }

    @AfterEach
    void close() throws Exception {
        finished.countDown();
        server.stop(0);
        workers.shutdownNow();
        factory.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/", "/api/ai", "/api/ai/", "/api/ai//api/ai"})
    void asksTheHostRootOnceWithOnlyTheInternalToken(String suffix) {
        answer = json(200, "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}");

        assertThat(readiness(root() + suffix).ask(TOKEN)).isEqualTo(new PaidAiReady(true, List.of(
            PaidAiFeature.ROUTINE, PaidAiFeature.DIET, PaidAiFeature.WORKOUT, PaidAiFeature.SUPPLEMENT)));

        assertThat(received).hasSize(1);
        assertThat(received.getFirst().line()).isEqualTo("GET " + PATH);
        Headers headers = received.getFirst().headers();
        // 계약의 X-FitCore-Internal-Token 과 같은 헤더다. 이름은 대소문자를 구분하지 않는다.
        assertThat(headers.get("X-FitCore-Internal-Token")).containsExactly(TOKEN);
        assertThat(headers.keySet()).filteredOn(name -> name.toLowerCase().startsWith("x-")).hasSize(1);
        assertThat(headers.containsKey("Authorization")).isFalse();
    }

    @Test
    void keepsOnlyKnownPaidFeaturesInAFixedOrder() {
        answer = json(200, "{\"readyFeatures\":[\"SUPPLEMENT\",\"IMAGE\",\"STT\",\"diet\",\" WORKOUT\",\"gpt-secret\","
            + "\"ROUTINE\",\"ROUTINE\"],\"paidReady\":true,\"model\":\"hidden\"}");

        assertThat(readiness().ask(TOKEN))
            .isEqualTo(new PaidAiReady(true, List.of(PaidAiFeature.ROUTINE, PaidAiFeature.SUPPLEMENT)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"paidReady\":false,\"readyFeatures\":" + ALL + "}",
        "{\"paidReady\":\"true\",\"readyFeatures\":" + ALL + "}",
        "{\"paidReady\":1,\"readyFeatures\":" + ALL + "}",
        "{\"paidReady\":null,\"readyFeatures\":" + ALL + "}",
        "{\"readyFeatures\":" + ALL + "}",
        "{\"paidready\":true,\"readyFeatures\":" + ALL + "}",
        "{\"paidReady\":true}",
        "{\"paidReady\":true,\"readyFeatures\":null}",
        "{\"paidReady\":true,\"readyFeatures\":[]}",
        "{\"paidReady\":true,\"readyFeatures\":\"ROUTINE\"}",
        "{\"paidReady\":true,\"readyFeatures\":{\"ROUTINE\":true}}",
        "{\"paidReady\":true,\"readyFeatures\":[\"ROUTINE\",1]}",
        "{\"paidReady\":true,\"readyFeatures\":[[\"ROUTINE\"]]}",
        "{\"paidReady\":true,\"readyFeatures\":[\"routine\",\"IMAGE\"]}",
        "{\"paidReady\":false,\"paidReady\":true,\"readyFeatures\":" + ALL + "}",
        "{\"paidReady\":true,\"readyFeatures\":" + ALL + "} {}",
        "{\"paidReady\":true,\"readyFeatures\":[\"ROUTINE\"",
        "[{\"paidReady\":true,\"readyFeatures\":" + ALL + "}]",
        "true", "null", "\"ready\"", "<html>ok</html>", "", "   "
    })
    void anythingButAnExactYesIsNotReady(String body) {
        answer = json(200, body);
        assertRefusedAfter(1);
    }

    @Test
    void anOversizedAnswerIsNotRead() {
        String padding = " ".repeat(PaidAiReadiness.MAX_BODY);
        answer = json(200, "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}" + padding);
        assertRefusedAfter(1);
    }

    /** 404 는 이 경로가 없는 예전 AI 서버다. 본문이 그럴듯해도 200 이 아니면 믿지 않고 다시 묻지도 않는다. */
    @ParameterizedTest
    @ValueSource(ints = {201, 202, 206, 400, 401, 403, 404, 405, 429, 500, 502, 503, 504})
    void anyOtherStatusIsNotReadyAndIsNotRetried(int status) {
        answer = json(status, "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}");
        assertRefusedAfter(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void redirectsAreNotFollowedSoTheTokenStaysOnTheHost(int status) {
        answer = exchange -> {
            if (PATH.equals(exchange.getRequestURI().toString())) {
                exchange.getResponseHeaders().set("Location", root() + "/elsewhere");
                json(status, "{}").handle(exchange);
            } else {
                json(200, "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}").handle(exchange);
            }
        };

        assertRefusedAfter(1);
        assertThat(received.getFirst().line()).isEqualTo("GET " + PATH);
    }

    @Test
    void aSilentHostIsGivenUpQuicklyAndAskedOnlyOnce(CapturedOutput output) {
        answer = exchange -> awaitEnd();
        assertRefusedWithinTheDeadline();
        assertThat(received).hasSize(1);
        // 일반 AI 응답의 65초가 아니라 이 경로의 2초 소켓 제한이 먼저 끊는다.
        assertThat(output.getAll()).contains("reason=ResourceAccessException").doesNotContain("reason=DEADLINE");
    }

    /** 소켓 제한은 바이트가 올 때마다 다시 시작한다. 전체 시간을 따로 막지 않으면 끝나지 않는다. */
    @Test
    void aTricklingAnswerCannotOutliveTheDeadline(CapturedOutput output) throws Exception {
        CountDownLatch disconnected = new CountDownLatch(1);
        answer = trickle(disconnected);

        assertRefusedWithinTheDeadline();

        assertThat(output.getAll()).contains("reason=DEADLINE");
        assertThat(received).hasSize(1);
        assertThat(disconnected.await(5, TimeUnit.SECONDS)).as("the abandoned connection is closed").isTrue();
    }

    /** 연결 12개를 유료 요청과 나눠 쓴다. 포기한 확인이 연결을 돌려주지 않으면 그 뒤의 AI 요청이 모두 막힌다. */
    @Test
    void abandonedChecksGiveTheirConnectionsBack() throws Exception {
        answer = trickle(new CountDownLatch(12));
        List<Callable<PaidAiReady>> checks = Collections.nCopies(12, () -> readiness().ask(TOKEN));
        for (Future<PaidAiReady> check : workers.invokeAll(checks)) {
            assertThat(check.get()).isSameAs(PaidAiReady.NO);
        }
        assertThat(received).hasSize(12);

        answer = json(200, "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}");
        for (int i = 0; i < 12; i++) {
            assertThat(readiness().ask(TOKEN).paidReady()).isTrue();
        }
    }

    @Test
    void aDroppedConnectionIsNotRetried() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket dropping = new ServerSocket(0, 10, LOOPBACK)) {
            workers.submit(() -> {
                while (!dropping.isClosed()) {
                    try (var connection = dropping.accept()) {
                        connections.incrementAndGet();
                        connection.getInputStream().read(new byte[1024]);
                    }
                }
                return null;
            });

            assertThat(readiness("http://127.0.0.1:" + dropping.getLocalPort()).ask(TOKEN)).isSameAs(PaidAiReady.NO);
            pause(200);
            assertThat(connections).hasValue(1);
        }
    }

    @Test
    void anUnreachableOrUnusableAddressIsNotReady() throws Exception {
        int unused;
        try (ServerSocket socket = new ServerSocket(0, 1, LOOPBACK)) {
            unused = socket.getLocalPort();
        }
        assertThat(readiness("http://127.0.0.1:" + unused).ask(TOKEN)).isSameAs(PaidAiReady.NO);
        assertThat(readiness("").ask(TOKEN)).isSameAs(PaidAiReady.NO);
    }

    @ParameterizedTest
    @EnumSource(value = PrepaidMode.class, names = {"OFF", "CLOSED"})
    void theHostIsNotAskedUnlessPrepaidIsFullyConfigured(PrepaidMode mode) {
        answer = json(200, "{\"paidReady\":true,\"readyFeatures\":" + ALL + "}");
        PaidAiReadiness readiness = new PaidAiReadiness(mode, root(), factory);

        assertThat(readiness.ask(TOKEN)).isSameAs(PaidAiReady.NO);

        assertThat(received).isEmpty();
        for (PaidAiRoute route : PaidAiRoute.values()) {
            // 선불을 골랐는데 설정이 빠진 서버는 묻지 않고 닫는다. 선불이 아니면 아예 관여하지 않는다.
            assertThat(readiness.appliesTo(route)).as(route.name())
                .isEqualTo(mode == PrepaidMode.CLOSED && route != PaidAiRoute.STT);
        }
    }

    @Test
    void logsNeverCarryTheTokenTheAddressOrTheAnswer(CapturedOutput output) {
        answer = json(503, "{\"detail\":\"internal-detail\"}");
        readiness().ask(TOKEN);
        answer = json(200, "internal-detail");
        readiness().ask(TOKEN);
        readiness("http://127.0.0.1:1").ask(TOKEN);

        assertThat(output.getAll()).contains("event=paid_ai_not_ready reason=STATUS_503")
            .doesNotContain(TOKEN, "127.0.0.1", root(), "internal-detail");
    }

    private void assertRefusedAfter(int requests) {
        assertThat(readiness().ask(TOKEN)).isSameAs(PaidAiReady.NO);
        assertThat(received).hasSize(requests);
    }

    private void assertRefusedWithinTheDeadline() {
        long started = System.nanoTime();
        assertThat(readiness().ask(TOKEN)).isSameAs(PaidAiReady.NO);
        // 계약의 3초에 느린 테스트 기계의 여유만 더한 값. DEADLINE 을 늘리면 실패해야 하므로 상수를 쓰지 않는다.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(4500));
    }

    private PaidAiReadiness readiness() {
        return readiness(root());
    }

    private PaidAiReadiness readiness(String url) {
        return new PaidAiReadiness(PrepaidMode.OPEN, url, factory);
    }

    private String root() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpHandler json(int status, String body) {
        return exchange -> {
            try (exchange) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        };
    }

    /** 200 을 보낸 뒤 본문을 조금씩 끝없이 보낸다. 상대가 끊으면 disconnected 를 센다. */
    private HttpHandler trickle(CountDownLatch disconnected) {
        return exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream body = exchange.getResponseBody()) {
                while (finished.getCount() > 0) {
                    body.write(' ');
                    body.flush();
                    pause(100);
                }
            } catch (IOException e) {
                disconnected.countDown();
            }
        };
    }

    private void awaitEnd() {
        try {
            finished.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
