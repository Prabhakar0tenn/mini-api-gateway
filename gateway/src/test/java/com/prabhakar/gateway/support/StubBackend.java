package com.prabhakar.gateway.support;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A tiny fake backend for integration tests, built on the JDK's own HttpServer (no extra dependencies).
 * It answers every path with its own name, and remembers the last request it saw.
 */
public class StubBackend implements AutoCloseable {

    /** What the stub saw on its most recent request. */
    public record Received(String method, String uri, Map<String, String> headers, String body) {
    }

    private final String name;
    private final HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicReference<Received> last = new AtomicReference<>();
    private volatile int status = 200;
    private volatile long delayMs = 0;
    private final AtomicInteger failuresRemaining = new AtomicInteger();

    public StubBackend(String name) {
        this(name, 0);
    }

    /** @param port fixed port, or 0 to let the OS choose a free one */
    public StubBackend(String name, int port) {
        this.name = name;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        exchange.getRequestHeaders().forEach((k, v) -> headers.put(k, String.join(",", v)));
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        if (!exchange.getRequestURI().getPath().equals("/health")) {
            hits.incrementAndGet();
            last.set(new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(), headers, body));
        }

        byte[] response = name.getBytes(StandardCharsets.UTF_8);
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        exchange.getResponseHeaders().add("X-Stub-Header", "stub-value");
        boolean failThisOne = !exchange.getRequestURI().getPath().equals("/health")
                && failuresRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0;
        exchange.sendResponseHeaders(failThisOne ? 500 : status, response.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(response);
        }
    }

    public String url() {
        return "http://127.0.0.1:" + port();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String name() {
        return name;
    }

    public int hits() {
        return hits.get();
    }

    public Received last() {
        return last.get();
    }

    public void respondWithStatus(int status) {
        this.status = status;
    }

    public void delayResponsesBy(long delayMs) {
        this.delayMs = delayMs;
    }

    /** The next {@code count} non-health requests answer 500, then the stub behaves normally again. */
    public void failNext(int count) {
        failuresRemaining.set(count);
    }

    public void stop() {
        server.stop(0);
    }

    @Override
    public void close() {
        stop();
    }
}
