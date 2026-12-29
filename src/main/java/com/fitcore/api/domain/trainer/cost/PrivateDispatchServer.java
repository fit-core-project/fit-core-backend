package com.fitcore.api.domain.trainer.cost;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * AI 서버 한 대만 쓰는 비공개 창구. 공개 웹 서버와 포트, 스레드를 나누지 않는다.
 *
 * <p>승인만 200 이고 거절과 오류는 모두 본문도 서명도 없는 403 이다. 대기열이 차면 응답 없이 연결을 끊는다.
 */
@Slf4j
final class PrivateDispatchServer implements AutoCloseable {
    static final String PATH = "/internal/ai/reservation";
    static final String MAC_HEADER = "X-Fitcore-Mac";
    static final int MAX_BODY = 512;
    static final int WORKERS = 4;
    static final int QUEUE = 16;

    private static final String MAX_REQUEST_SECONDS = "sun.net.httpserver.maxReqTime";
    private static final byte[] OK = "OK".getBytes(StandardCharsets.US_ASCII);

    static {
        // JDK 서버는 요청을 끝까지 받는 시간에 제한이 없어, 느린 연결 몇 개가 작업 스레드를 계속 붙잡을 수 있다.
        // 대기열에서 기다린 시간도 포함한다. JDK HttpServer 에만 쓰이고 첫 서버를 만들 때 한 번 읽힌다.
        if (System.getProperty(MAX_REQUEST_SECONDS) == null) {
            System.setProperty(MAX_REQUEST_SECONDS, "5");
        }
    }

    private final InetAddress peer;
    private final PrivateDispatchVerifier verifier;
    private final HttpServer http;
    private final ThreadPoolExecutor workers;

    /** 반환하면 이미 듣고 있다. bind 에 적힌 주소에서만 듣는다. */
    PrivateDispatchServer(InetSocketAddress bind, InetAddress peer, PrivateDispatchVerifier verifier)
        throws IOException {
        this.peer = peer;
        this.verifier = verifier;
        this.http = HttpServer.create(bind, QUEUE);
        this.workers = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE), new CustomizableThreadFactory("ai-dispatch-"));
        this.workers.allowCoreThreadTimeOut(true);
        // 모든 경로를 직접 받아 상대 주소부터 확인한다.
        http.createContext("/", this::handle);
        http.setExecutor(workers);
        http.start();
    }

    InetSocketAddress address() {
        return http.getAddress();
    }

    /**
     * 새 요청은 바로 끊고, 진행 중인 요청이 커밋하고 답한 뒤 포트를 닫는다. 그래야 DB 연결이 먼저 닫히지 않는다.
     * JDK 21 의 stop(초) 은 할 일이 없어도 그 시간을 다 기다리므로 작업 스레드를 먼저 비우고 stop(0) 을 부른다.
     */
    @Override
    public void close() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(PrivateDispatchLedger.TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            http.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Optional<String> approval = check(exchange);
            Headers headers = exchange.getResponseHeaders();
            headers.set("Connection", "close");
            if (approval.isEmpty()) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            headers.set("Content-Type", "text/plain");
            headers.set(MAC_HEADER, approval.get());
            exchange.sendResponseHeaders(200, OK.length);
            exchange.getResponseBody().write(OK);
        }
    }

    private Optional<String> check(HttpExchange exchange) {
        try {
            // 전달 헤더는 보지 않는다. 실제 연결의 상대 주소만 믿는다.
            if (!peer.equals(exchange.getRemoteAddress().getAddress())) {
                log.warn("event=ai_dispatch_denied reason=PEER");
                return Optional.empty();
            }
            Headers headers = exchange.getRequestHeaders();
            if (!"POST".equals(exchange.getRequestMethod()) || !PATH.equals(exchange.getRequestURI().toString())
                || !"text/plain".equals(single(headers, "Content-Type"))) {
                log.warn("event=ai_dispatch_denied reason=REQUEST");
                return Optional.empty();
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) {
                log.warn("event=ai_dispatch_denied reason=SIZE");
                return Optional.empty();
            }
            return verifier.approve(body, single(headers, MAC_HEADER));
        } catch (IOException | RuntimeException e) {
            // 예외 메시지에는 값이 섞일 수 있어 종류만 남긴다.
            log.warn("event=ai_dispatch_denied reason=ERROR type={}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 같은 헤더가 둘 이상이면 없는 것으로 본다. */
    private static String single(Headers headers, String name) {
        List<String> values = headers.get(name);
        return values != null && values.size() == 1 ? values.get(0) : null;
    }
}
