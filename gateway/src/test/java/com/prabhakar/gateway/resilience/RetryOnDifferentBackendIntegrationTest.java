package com.prabhakar.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;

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

/** A GET to a failing backend is retried on the OTHER backend, so the client never sees the failure. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.rate-limit.enabled=false",
        "gateway.health.passive.consecutive-failures=1000",
        "gateway.resilience.circuit-breaker.window-size=1000",
        "gateway.resilience.circuit-breaker.minimum-calls=1000",
        "gateway.resilience.retry.initial-backoff=1ms"
})
class RetryOnDifferentBackendIntegrationTest {

    private static final StubBackend BROKEN = new StubBackend("BROKEN");
    private static final StubBackend GOOD = new StubBackend("GOOD");

    static {
        BROKEN.respondWithStatus(500);
    }

    @DynamicPropertySource
    static void backends(DynamicPropertyRegistry registry) {
        registry.add("gateway.backends[0].url", BROKEN::url);
        registry.add("gateway.backends[1].url", GOOD::url);
    }

    @AfterAll
    static void stop() {
        BROKEN.stop();
        GOOD.stop();
    }

    @Value("${local.server.port}")
    private int port;

    @Test
    void clientsAlwaysGetTheGoodBackendsAnswer() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/hello")).GET().build();

        int totalAttempts = 0;
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> response = client.send(request, BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("GOOD");
            totalAttempts += Integer.parseInt(response.headers().firstValue("X-Gateway-Attempts").orElseThrow());
        }

        // Every attempt hit exactly one of the stubs, and BROKEN was really tried (and failed) sometimes.
        assertThat(BROKEN.hits() + GOOD.hits()).isEqualTo(totalAttempts);
        assertThat(BROKEN.hits()).isGreaterThan(0);
        assertThat(totalAttempts).isGreaterThan(10); // some requests needed a second attempt
    }
}
