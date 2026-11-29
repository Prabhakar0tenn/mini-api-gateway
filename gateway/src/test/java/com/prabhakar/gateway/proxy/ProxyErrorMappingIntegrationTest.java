package com.prabhakar.gateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.prabhakar.gateway.support.StubBackend;

/** 502 (cannot connect) and 504 (too slow) as seen by a real client. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "gateway.proxy.request-timeout=500ms")
class ProxyErrorMappingIntegrationTest {

    private static final StubBackend SLOW = new StubBackend("slow");
    private static final int CLOSED_PORT = findClosedPort();

    static {
        SLOW.delayResponsesBy(3000);
    }

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", () -> "http://127.0.0.1:" + CLOSED_PORT);
        registry.add("gateway.backends[1].url", SLOW::url);
    }

    @AfterAll
    static void stop() {
        SLOW.stop();
    }

    @Value("${local.server.port}")
    private int port;

    private static int findClosedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void returns502WhenBackendRefusesConnectionAnd504WhenBackendIsTooSlow() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello"))
                .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build(); // POST: never retried

        // Round robin: the first request that hits the closed port must be 502, the one that hits SLOW must be 504.
        HttpResponse<String> first = client.send(request, BodyHandlers.ofString());
        HttpResponse<String> second = client.send(request, BodyHandlers.ofString());

        assertThat(java.util.Set.of(first.statusCode(), second.statusCode())).containsExactlyInAnyOrder(502, 504);
        assertThat(first.body()).contains("requestId");
    }
}
