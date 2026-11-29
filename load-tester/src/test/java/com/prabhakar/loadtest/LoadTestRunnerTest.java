package com.prabhakar.loadtest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

/** Runs the real load generator against a tiny JDK HTTP server for one second. */
class LoadTestRunnerTest {

    private HttpServer server;
    private final AtomicReference<String> lastApiKey = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private URI startServer(int status) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            lastApiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/hello");
    }

    private static LoadTestResult run(URI target, String apiKey) throws Exception {
        return new LoadTestRunner().run(new LoadTestConfig(target, 5, Duration.ofSeconds(1), apiKey));
    }

    @Test
    void countsSuccessfulRequestsAndRecordsLatencies() throws Exception {
        LoadTestResult r = run(startServer(200), null);

        assertTrue(r.total() > 0);
        assertEquals(r.total(), r.success());
        assertEquals(0, r.errors());
        assertEquals(r.success(), r.successLatenciesNanosSorted().length);
        assertTrue(r.requestsPerSecond() > 0);
        assertTrue(r.elapsedSeconds() >= 1.0);
    }

    @Test
    void latenciesAreSortedAscending() throws Exception {
        long[] latencies = run(startServer(200), null).successLatenciesNanosSorted();

        for (int i = 1; i < latencies.length; i++) {
            assertTrue(latencies[i - 1] <= latencies[i]);
        }
    }

    @Test
    void countsRateLimitedResponsesSeparately() throws Exception {
        LoadTestResult r = run(startServer(429), null);

        assertTrue(r.total() > 0);
        assertEquals(r.total(), r.rateLimited());
        assertEquals(0, r.success());
        assertEquals(0, r.errors());
        assertEquals(0, r.successLatenciesNanosSorted().length);
    }

    @Test
    void countsServerErrors() throws Exception {
        LoadTestResult r = run(startServer(503), null);

        assertEquals(r.total(), r.serverErrors());
        assertEquals(r.total(), r.errors());
    }

    @Test
    void countsConnectionFailuresAsNetworkErrors() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        LoadTestResult r = run(URI.create("http://127.0.0.1:" + closedPort + "/x"), null);

        assertTrue(r.total() > 0);
        assertEquals(r.total(), r.networkErrors());
    }

    @Test
    void sendsTheApiKeyHeader() throws Exception {
        run(startServer(200), "my-key");

        assertEquals("my-key", lastApiKey.get());
    }
}
