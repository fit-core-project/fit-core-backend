package com.fitcore.api.domain.trainer.cost;

import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.CLAIM_BODY;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.CLAIM_REQUEST_MAC;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.CLAIM_RESPONSE_MAC;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.NOW;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.RESERVATION;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.ascii;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.claim;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.hmac;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.sign;
import static com.fitcore.api.domain.trainer.cost.PrivateDispatchFixture.unused;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 루프백에서만 여는 실제 HTTP 서버와 빈 H2. 외부 네트워크는 쓰지 않는다. */
class PrivateDispatchServerTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final String MAC = "X-Fitcore-Mac";

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5)).build();
    private PrivateDispatchFixture db;
    private PrivateDispatchServer server;

    @BeforeEach
    void open() throws Exception {
        db = new PrivateDispatchFixture();
        server = new PrivateDispatchServer(new InetSocketAddress(LOOPBACK, 0), LOOPBACK, db.verifier());
    }

    @AfterEach
    void close() throws Exception {
        client.shutdownNow();
        server.close();
        db.close();
    }

    @Test
    void sharedFixtureIsApprovedOnceWithTheExactSignedAnswer() throws Exception {
        HttpResponse<byte[]> approved = send(CLAIM_BODY, CLAIM_REQUEST_MAC);

        assertThat(approved.statusCode()).isEqualTo(200);
        assertThat(approved.body()).isEqualTo(new byte[] {'O', 'K'});
        assertThat(approved.headers().allValues(MAC)).containsExactly(CLAIM_RESPONSE_MAC);
        assertThat(db.claims()).isEqualTo(1);

        assertDenied(send(CLAIM_BODY, CLAIM_REQUEST_MAC));
        assertDenied(send(claim(RESERVATION)));
        assertThat(db.claims()).isEqualTo(1);
        assertThat(db.money(RESERVATION)).isEqualTo("HELD:307200:0");
    }

    @Test
    void unusedIsConfirmedOnlyBeforeAClaimAndEachMessageWorksOnce() throws Exception {
        String body = unused(RESERVATION);
        HttpResponse<byte[]> confirmed = send(body);

        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(confirmed.headers().allValues(MAC)).containsExactly(hmac("fitcore-approved-v1:", ascii(body)));
        assertDenied(send(body));
        assertThat(db.money(RESERVATION)).isEqualTo("HELD:307200:0");

        assertThat(send(claim(RESERVATION)).statusCode()).isEqualTo(200);
        assertDenied(send(unused(RESERVATION)));
    }

    @Test
    void wrongSignatureOrHeaderIsRefusedBeforeTheLedger() throws Exception {
        assertDenied(send(CLAIM_BODY, "0".repeat(64)));
        assertDenied(send(CLAIM_BODY, CLAIM_REQUEST_MAC.toUpperCase()));
        assertDenied(send(CLAIM_BODY, CLAIM_RESPONSE_MAC));
        assertDenied(send(request(CLAIM_BODY).header("Content-Type", "text/plain")));
        assertDenied(send(request(CLAIM_BODY).header("Content-Type", "text/plain")
            .header(MAC, CLAIM_REQUEST_MAC).header(MAC, CLAIM_REQUEST_MAC)));
        assertDenied(send(request(CLAIM_BODY).header(MAC, CLAIM_REQUEST_MAC)));
        for (String type : List.of("application/json", "text/plain; charset=utf-8", "TEXT/PLAIN")) {
            assertDenied(send(request(CLAIM_BODY).header("Content-Type", type).header(MAC, CLAIM_REQUEST_MAC)));
        }
        assertThat(db.claims()).isZero();

        // 거절된 요청은 nonce 를 쓰지 않는다.
        assertThat(send(CLAIM_BODY, CLAIM_REQUEST_MAC).statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/internal/ai/reservation/", "/internal/ai/reservation?x=1", "/internal/ai",
        "/internal/ai/reservation/extra", "/internal/ai/%72eservation", "//internal/ai/reservation"})
    void onlyTheExactPathIsAnswered(String path) throws Exception {
        assertDenied(send(signed(HttpRequest.newBuilder(uri(path)).POST(BodyPublishers.ofString(CLAIM_BODY)))));
        assertThat(db.claims()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT", "PATCH", "DELETE", "OPTIONS"})
    void onlyPostIsAnswered(String method) throws Exception {
        assertDenied(send(signed(HttpRequest.newBuilder(uri(PrivateDispatchServer.PATH))
            .method(method, BodyPublishers.ofString(CLAIM_BODY)))));
        assertThat(db.claims()).isZero();
    }

    @Test
    void signedButMalformedOversizedOrStaleBodiesAreRefused() throws Exception {
        assertDenied(send(CLAIM_BODY + "\n"));
        assertDenied(send(CLAIM_BODY.replace("DIET", "diet")));
        assertDenied(send(""));
        assertDenied(send("x".repeat(513)));
        assertDenied(send("x".repeat(60_000)));
        assertDenied(send(claim(NOW.minusSeconds(31), RESERVATION)));
        assertDenied(send(claim(NOW.plusSeconds(31), RESERVATION)));
        assertThat(db.claims()).isZero();
    }

    /** 전달 헤더가 허용된 주소를 말해도 실제 연결의 주소만 본다. */
    @Test
    void anyOtherPeerIsRefusedEvenWithAValidSignature() throws Exception {
        InetAddress allowed = InetAddress.getByAddress(new byte[] {127, 0, 0, 2});
        try (var other = new PrivateDispatchServer(new InetSocketAddress(LOOPBACK, 0), allowed, db.verifier())) {
            URI uri = URI.create("http://127.0.0.1:" + other.address().getPort() + PrivateDispatchServer.PATH);
            assertDenied(send(signed(HttpRequest.newBuilder(uri).POST(BodyPublishers.ofString(CLAIM_BODY)))
                .header("X-Forwarded-For", "127.0.0.2").header("Forwarded", "for=127.0.0.2")));
        }
        assertThat(db.claims()).isZero();
    }

    @Test
    void ledgerFailureIsRefusedAndTheNonceStaysUsed() throws Exception {
        db.jdbc.update("DELETE FROM ai_budget_lock");
        assertDenied(send(CLAIM_BODY, CLAIM_REQUEST_MAC));

        db.jdbc.update("INSERT INTO ai_budget_lock (lock_id) VALUES (1)");
        assertDenied(send(CLAIM_BODY, CLAIM_REQUEST_MAC));
        assertThat(db.claims()).isZero();
    }

    @Test
    void nonceIsRememberedForAsLongAsItsMessageIsFresh() throws Exception {
        // 시계가 30초 빠른 AI 서버: 이 요청은 앞으로 60초 동안 유효하다.
        String early = unused(RESERVATION).replace("1800000000", "1800000030");
        assertThat(send(early).statusCode()).isEqualTo(200);

        db.clock.set(NOW.plusSeconds(60));
        assertDenied(send(early));
        assertThat(send(unused(RESERVATION).replace("1800000000", "1800000060")).statusCode()).isEqualTo(200);
    }

    @Test
    void simultaneousRequestsForOneReservationSucceedOnce() throws Exception {
        List<CompletableFuture<Integer>> answers = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            answers.add(status(claim(RESERVATION)));
        }
        assertThat(answers).extracting(CompletableFuture::join).filteredOn(code -> code == 200).hasSize(1);
        assertThat(db.claims()).isEqualTo(1);
    }

    /** 작업 스레드와 대기열이 다 차면 넘친 연결은 승인 없이 끊기고, 풀린 뒤에는 다시 답한다. */
    @Test
    void overflowIsDroppedAndTheListenerRecovers() throws Exception {
        List<CompletableFuture<Integer>> answers = new ArrayList<>();
        try (Connection blocker = db.dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE").next();
            for (int i = 0; i < 40; i++) {
                answers.add(status(claim(RESERVATION)));
            }
            Thread.sleep(700);
            assertThat(answers).filteredOn(CompletableFuture::isDone)
                .hasSizeGreaterThanOrEqualTo(40 - PrivateDispatchServer.WORKERS - PrivateDispatchServer.QUEUE)
                .allSatisfy(answer -> assertThat(answer.join()).isZero());
            blocker.commit();
        }
        assertThat(answers).extracting(CompletableFuture::join).filteredOn(code -> code == 200).hasSize(1);
        assertThat(db.claims()).isEqualTo(1);

        String next = UUID.randomUUID().toString();
        db.hold(next);
        assertThat(send(claim(next)).statusCode()).isEqualTo(200);
    }

    /** 헤더나 본문을 끝내지 않는 연결이 작업 스레드를 모두 잡아도 서버가 먼저 끊고 다시 답한다. */
    @Test
    void slowSendersAreCutOffAndTheListenerRecovers() throws Exception {
        String start = "POST /internal/ai/reservation HTTP/1.1\r\nHost: x\r\n";
        String withoutBody = start + "Content-Type: text/plain\r\nContent-Length: 100\r\n\r\nCLAIM|";
        List<Socket> slow = new ArrayList<>();
        try {
            for (int i = 0; i < PrivateDispatchServer.WORKERS; i++) {
                Socket socket = new Socket(LOOPBACK, server.address().getPort());
                socket.setSoTimeout(15_000);
                socket.getOutputStream().write(ascii(i % 2 == 0 ? start : withoutBody));
                slow.add(socket);
            }
            for (Socket socket : slow) {
                assertThat(cutOffWithoutApproval(socket)).isTrue();
            }
            assertThat(send(claim(RESERVATION)).statusCode()).isEqualTo(200);
        } finally {
            for (Socket socket : slow) {
                socket.close();
            }
        }
    }

    /** 이미 커밋을 기다리는 요청은 끝까지 답하고, 그 뒤에는 포트가 닫혀 있다. 할 일이 없으면 기다리지 않는다. */
    @Test
    void closingFinishesTheRequestInProgressAndThenRefusesConnections() throws Exception {
        int port = server.address().getPort();
        CompletableFuture<Integer> inProgress;
        CompletableFuture<Void> closing;
        try (Connection blocker = db.dataSource.getConnection(); Statement statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.executeQuery("SELECT lock_id FROM ai_budget_lock WHERE lock_id = 1 FOR UPDATE").next();
            inProgress = status(claim(RESERVATION));
            Thread.sleep(500);
            closing = CompletableFuture.runAsync(server::close);
            Thread.sleep(300);
            assertThat(inProgress).isNotDone();
            assertThat(closing).isNotDone();
            blocker.commit();
        }
        assertThat(inProgress.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        closing.get(10, TimeUnit.SECONDS);
        assertThat(db.claims()).isEqualTo(1);
        assertThatThrownBy(() -> new Socket(LOOPBACK, port).close())
            .isInstanceOf(ConnectException.class);

        long started = System.nanoTime();
        server.close();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
    }

    // ---------------------------------------------------------------- helpers

    /** 서버가 끊을 때까지 읽는다. 끊지 않으면 SocketTimeoutException 이 난다. */
    private static boolean cutOffWithoutApproval(Socket socket) throws IOException {
        try {
            return !new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).contains(" 200 ");
        } catch (SocketException e) {
            return true; // RST
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.address().getPort() + path);
    }

    private HttpRequest.Builder request(String body) {
        return HttpRequest.newBuilder(uri(PrivateDispatchServer.PATH)).POST(BodyPublishers.ofString(body));
    }

    private static HttpRequest.Builder signed(HttpRequest.Builder request) {
        return request.header("Content-Type", "text/plain").header(MAC, CLAIM_REQUEST_MAC);
    }

    private HttpResponse<byte[]> send(String body) throws Exception {
        return send(body, sign(ascii(body)));
    }

    private HttpResponse<byte[]> send(String body, String mac) throws Exception {
        return send(request(body).header("Content-Type", "text/plain").header(MAC, mac));
    }

    private HttpResponse<byte[]> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(20)).build(), BodyHandlers.ofByteArray());
    }

    /** 응답 없이 끊기면 0. */
    private CompletableFuture<Integer> status(String body) {
        HttpRequest request = request(body).header("Content-Type", "text/plain").header(MAC, sign(ascii(body)))
            .timeout(Duration.ofSeconds(20)).build();
        return client.sendAsync(request, BodyHandlers.discarding()).handle((response, error) ->
            error == null ? response.statusCode() : 0);
    }

    private static void assertDenied(HttpResponse<byte[]> response) {
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue(MAC)).isEmpty();
        assertThat(response.headers().firstValue("Location")).isEmpty();
    }
}
