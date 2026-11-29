package com.prabhakar.gateway.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.prabhakar.gateway.support.StubBackend;

class HttpHealthProbeTest {

    private final BackendRegistry registry = new BackendRegistry();
    private final HttpHealthProbe probe = new HttpHealthProbe(HttpClient.newHttpClient(), "/health",
            Duration.ofMillis(500));
    private StubBackend stub;

    @AfterEach
    void stop() {
        if (stub != null) {
            stub.stop();
        }
    }

    @Test
    void healthyWhenBackendAnswers200() {
        stub = new StubBackend("A");

        assertThat(probe.isHealthy(registry.add(stub.url(), 1))).isTrue();
    }

    @Test
    void unhealthyWhenBackendAnswers500() {
        stub = new StubBackend("A");
        stub.respondWithStatus(500);

        assertThat(probe.isHealthy(registry.add(stub.url(), 1))).isFalse();
    }

    @Test
    void unhealthyWhenBackendIsTooSlow() {
        stub = new StubBackend("A");
        stub.delayResponsesBy(2000);

        assertThat(probe.isHealthy(registry.add(stub.url(), 1))).isFalse();
    }

    @Test
    void unhealthyWhenNothingListens() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        assertThat(probe.isHealthy(registry.add("http://127.0.0.1:" + closedPort, 1))).isFalse();
    }
}
